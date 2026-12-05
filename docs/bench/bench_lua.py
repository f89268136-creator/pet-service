#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""对 TokenBucketLimiter / SeckillServiceImpl 中的 Lua 脚本做并发压测（脚本内容与源码逐字一致）。"""
import statistics
import threading
import time

import bench

# ---- 与 TokenBucketLimiter.TOKEN_BUCKET_SCRIPT 一致 ----
TOKEN_BUCKET = (
    "local key = KEYS[1]\n"
    "local capacity = tonumber(ARGV[1])\n"
    "local rate = tonumber(ARGV[2])\n"
    "local now = tonumber(ARGV[3])\n"
    "local ttl = tonumber(ARGV[4])\n"
    "local data = redis.call('hmget', key, 'tokens', 'ts')\n"
    "local tokens = tonumber(data[1])\n"
    "local ts = tonumber(data[2])\n"
    "if tokens == nil or ts == nil then\n"
    "  tokens = capacity\n"
    "  ts = now\n"
    "end\n"
    "local delta = math.max(0, now - ts) / 1000\n"
    "tokens = math.min(capacity, tokens + delta * rate)\n"
    "if tokens < 1 then\n"
    "  redis.call('hmset', key, 'tokens', tokens, 'ts', now)\n"
    "  redis.call('expire', key, ttl)\n"
    "  return 0\n"
    "end\n"
    "redis.call('hmset', key, 'tokens', tokens - 1, 'ts', now)\n"
    "redis.call('expire', key, ttl)\n"
    "return 1"
)

# ---- 与 SeckillServiceImpl.GRAB_SCRIPT 一致 ----
GRAB = (
    "if redis.call('sismember', KEYS[2], ARGV[1]) == 1 then return -2 end\n"
    "local stock = redis.call('get', KEYS[1])\n"
    "if not stock then return -3 end\n"
    "if tonumber(stock) <= 0 then return -1 end\n"
    "redis.call('decr', KEYS[1])\n"
    "redis.call('sadd', KEYS[2], ARGV[1])\n"
    "return tonumber(stock) - 1"
)


def burst(n, fn):
    out = [None] * n
    gate = threading.Barrier(n)

    def run(i):
        r = bench.Redis()
        try:
            gate.wait(timeout=30)
            out[i] = fn(r, i)
        except Exception as e:
            out[i] = "ERR:%s" % e
        finally:
            r.close()

    ts = [threading.Thread(target=run, args=(i,)) for i in range(n)]
    t0 = time.perf_counter()
    for t in ts:
        t.start()
    for t in ts:
        t.join(120)
    return out, (time.perf_counter() - t0) * 1000


def test_bucket():
    r = bench.Redis()
    r.cmd("DEL", "bench:bucket")
    cap, rate = 100, 50
    out, ms = burst(200, lambda c, i: c.cmd("EVAL", TOKEN_BUCKET, 1, "bench:bucket",
                                            cap, rate, int(time.time() * 1000), 300))
    passed = sum(1 for x in out if x == 1)
    print("令牌桶(容量100/50每秒) 200 并发: 放行 %d, 限流 %d, 耗时 %.0f ms"
          % (passed, 200 - passed, ms))
    time.sleep(1.0)
    out2, ms2 = burst(80, lambda c, i: c.cmd("EVAL", TOKEN_BUCKET, 1, "bench:bucket",
                                             cap, rate, int(time.time() * 1000), 300))
    passed2 = sum(1 for x in out2 if x == 1)
    print("间隔 1s 后 80 并发: 放行 %d, 限流 %d（理论补充 50）" % (passed2, 80 - passed2))
    r.close()


def test_grab():
    r = bench.Redis()
    r.cmd("DEL", "bench:stock", "bench:users")
    r.cmd("SET", "bench:stock", 100)
    out, ms = burst(400, lambda c, i: c.cmd("EVAL", GRAB, 2, "bench:stock", "bench:users", "u%d" % i))
    ok = sum(1 for x in out if isinstance(x, int) and x >= 0)
    sold = sum(1 for x in out if x == -1)
    err = [x for x in out if not isinstance(x, int)]
    stock = r.cmd("GET", "bench:stock")
    print("Lua 扣减(库存100) 400 并发: 抢到 %d, 售罄 %d, 异常 %d, 剩余库存=%s, 已购集合=%s"
          % (ok, sold, len(err), stock, r.cmd("SCARD", "bench:users")))

    r.cmd("DEL", "bench:stock2", "bench:users2")
    r.cmd("SET", "bench:stock2", 10000)
    out2, _ = burst(100, lambda c, i: c.cmd("EVAL", GRAB, 2, "bench:stock2", "bench:users2", "same-user"))
    ok2 = sum(1 for x in out2 if isinstance(x, int) and x >= 0)
    dup = sum(1 for x in out2 if x == -2)
    print("同一用户 100 并发（库存 10000）: 成功 %d, 重复购买拦截 %d, 剩余库存=%s"
          % (ok2, dup, r.cmd("GET", "bench:stock2")))
    r.close()


if __name__ == "__main__":
    test_bucket()
    test_grab()
