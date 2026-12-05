#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""PawSlot 指标验收脚本：真实调用运行中的服务，采集可复现数据。"""
import base64
import hashlib
import hmac
import json
import os
import re
import socket
import statistics
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

BASE = "http://localhost:8080"
MYSQL = r"D:\MySQL\MySQL Server 8.0\bin\mysql.exe"
LOG = r"C:\pet-e2e\bench-app.log"
# 与 application.yml 的 ${PET_USER_JWT_SECRET:change-me-user-jwt-secret} 保持一致；
# 若本机改过密钥，用环境变量覆盖，勿把真实密钥写进脚本
SECRET = os.environ.get("PET_USER_JWT_SECRET", "change-me-user-jwt-secret").encode()
DB = "pet_service"

# ---------- 基础工具 ----------

def b64(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=")


def make_jwt(uid):
    h = b64(json.dumps({"alg": "HS256"}, separators=(",", ":")).encode())
    p = b64(json.dumps({"userId": uid, "exp": 4102444800},
                       separators=(",", ":")).encode())
    sig = b64(hmac.new(SECRET, h + b"." + p, hashlib.sha256).digest())
    return (h + b"." + p + b"." + sig).decode()


class Redis:
    """极简 RESP 客户端，避免额外依赖。"""

    def __init__(self, host="127.0.0.1", port=6379, db=10):
        self.s = socket.create_connection((host, port), timeout=5)
        self.f = self.s.makefile("rb")
        if db:
            self.cmd("SELECT", db)

    def cmd(self, *args):
        out = [b"*%d\r\n" % len(args)]
        for a in args:
            a = str(a).encode()
            out.append(b"$%d\r\n%s\r\n" % (len(a), a))
        self.s.sendall(b"".join(out))
        return self._read()

    def _read(self):
        line = self.f.readline().rstrip(b"\r\n")
        t, body = line[:1], line[1:]
        if t == b"+":
            return body.decode()
        if t == b"-":
            return Exception(body.decode())
        if t == b":":
            return int(body)
        if t == b"$":
            n = int(body)
            if n == -1:
                return None
            data = self.f.read(n + 2)[:-2]
            return data.decode(errors="replace")
        if t == b"*":
            n = int(body)
            return [self._read() for _ in range(n)] if n > 0 else []
        return None

    def close(self):
        try:
            self.s.close()
        except Exception:
            pass


def sql(q):
    r = subprocess.run([MYSQL, "-h127.0.0.1", "-P3307", "-uroot", "-N", "-e",
                        "use %s; %s" % (DB, q)], capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(r.stderr)
    return [line.split("\t") for line in r.stdout.strip().splitlines() if line.strip()]


def http(method, path, token=None, body=None, timeout=30):
    url = BASE + path
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("authentication", token)
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode()
            cost = (time.perf_counter() - t0) * 1000
            return resp.status, json.loads(raw) if raw else {}, cost
    except urllib.error.HTTPError as e:
        cost = (time.perf_counter() - t0) * 1000
        return e.code, {"msg": e.reason}, cost
    except Exception as e:  # 超时等
        cost = (time.perf_counter() - t0) * 1000
        return 0, {"msg": str(e)}, cost


def log_size():
    try:
        return os.path.getsize(LOG)
    except OSError:
        return 0


def count_sql(start, pattern):
    """统计日志中新增的、命中指定表名的 SQL 条数（按行匹配）。"""
    if not os.path.exists(LOG):
        return -1
    with open(LOG, "rb") as f:
        f.seek(start)
        text = f.read().decode("utf-8", errors="replace")
    rx = re.compile(pattern, re.I)
    return sum(1 for line in text.splitlines()
               if "Preparing:" in line and rx.search(line))


def pct(xs, p):
    if not xs:
        return 0.0
    xs = sorted(xs)
    k = max(0, min(len(xs) - 1, int(round((p / 100.0) * (len(xs) - 1)))))
    return xs[k]


def run_parallel(fn, n, timeout=60):
    """n 个线程在同一时刻起跑，返回各自结果。"""
    results = [None] * n
    barrier = threading.Barrier(n)

    def wrap(i):
        try:
            barrier.wait(timeout=30)
            results[i] = fn(i)
        except Exception as e:
            results[i] = ("ERR", str(e))

    threads = [threading.Thread(target=wrap, args=(i,)) for i in range(n)]
    t0 = time.perf_counter()
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout)
    return results, (time.perf_counter() - t0)


# ---------- 准备数据 ----------

def prep(n=60):
    """创建 n 个测试用户与宠物，并写入可用令牌。"""
    r = Redis()
    exist = int(sql("select count(*) from user where openid like 'bench-%'")[0][0])
    if exist < n:
        vals = ",".join("('bench-%d','压测用户%d',now())" % (i, i) for i in range(exist, n))
        sql("insert into user(openid,name,create_time) values %s" % vals)
    rows = sql("select id from user where openid like 'bench-%' order by id")
    uids = [int(x[0]) for x in rows]
    have_pet = {int(x[0]) for x in sql("select user_id from pet where user_id in (%s)"
                                       % ",".join(map(str, uids or [0])))}
    need = [u for u in uids if u not in have_pet]
    if need:
        vals = ",".join("(%d,'压测宠物','DOG',now(),now())" % u for u in need)
        sql("insert into pet(user_id,name,species,create_time,update_time) values %s" % vals)
    pet_map = {int(a): int(b) for a, b in sql(
        "select user_id,min(id) from pet where user_id in (%s) group by user_id"
        % ",".join(map(str, uids or [0])))}
    for u in uids:
        r.cmd("SET", "pet:login:token:%d" % u, make_jwt(u), "EX", 7200)
    r.close()
    print("prep: users=%d pets=%d" % (len(uids), len(pet_map)))
    return uids, pet_map


# ---------- 测试项 ----------

def test_cache(uid):
    print("\n=== [1] 目录缓存：冷热耗时 / 穿透 / 击穿 / TTL 抖动 ===")
    r = Redis()
    key = "pet:catalog:service-item:1"
    url = "/user/service-item/list?categoryId=1"

    r.cmd("DEL", key)
    _, _, cold = http("GET", url, token=make_jwt(uid))
    warm = []
    for _ in range(30):
        _, _, c = http("GET", url, token=make_jwt(uid))
        warm.append(c)
    print("冷启动首次: %.1f ms" % cold)
    print("命中缓存 30 次: p50=%.1f ms  p95=%.1f ms  avg=%.1f ms"
          % (pct(warm, 50), pct(warm, 95), statistics.mean(warm)))

    # 穿透：不存在的分类
    before = int(r.cmd("INFO", "stats").split("keyspace_hits:")[1].split()[0]) if False else None
    mark = log_size()
    t0 = time.perf_counter()
    for _ in range(200):
        http("GET", "/user/service-item/list?categoryId=999999", token=make_jwt(uid))
    cost = (time.perf_counter() - t0) * 1000
    n_sql = count_sql(mark, r"from dish|FROM dish")
    empty_ttl = r.cmd("TTL", "pet:catalog:service-item:999999")
    print("穿透 200 次: DB 查询 %d 次, 总耗时 %.0f ms, 空值缓存 TTL=%s s"
          % (n_sql, cost, empty_ttl))

    # 击穿：删掉热点 key 后 50 并发
    r.cmd("DEL", key)
    mark = log_size()
    res, dur = run_parallel(lambda i: http("GET", url, token=make_jwt(uid)), 50)
    n_sql2 = count_sql(mark, r"from dish|FROM dish")
    codes = [x[1].get("code") for x in res if x and x[0] != "ERR"]
    print("击穿 50 并发打同一 key: 回源 SQL %d 次, 耗时 %.0f ms, 响应码=%s"
          % (n_sql2, dur * 1000, sorted(set(codes))))

    # TTL 抖动
    ttls = []
    for cid in (1, 2, 3, 4):
        http("GET", "/user/service-item/list?categoryId=%d" % cid, token=make_jwt(uid))
        t = r.cmd("TTL", "pet:catalog:service-item:%d" % cid)
        if isinstance(t, int) and t > 0:
            ttls.append(t)
    print("TTL 采样: %s" % ttls)

    info = r.cmd("INFO", "stats")
    hits = int(re.search(r"keyspace_hits:(\d+)", info).group(1))
    miss = int(re.search(r"keyspace_misses:(\d+)", info).group(1))
    print("Redis 累计命中率: %.2f%% (hits=%d misses=%d)"
          % (100.0 * hits / max(1, hits + miss), hits, miss))
    r.close()


def test_appointment(uids, pet_map):
    print("\n=== [2] 预约并发：时段超卖 / 同宠物重复下单 ===")
    sql("delete from order_detail where order_id in (select id from orders where slot_id=1)")
    sql("delete from orders where slot_id=1")
    sql("update appointment_slot set capacity=5, booked=0, status=1 where id=1")

    body = lambda pet: {"storeId": 1, "petId": pet, "slotId": 1, "serviceId": 1, "remark": "bench"}
    pool = uids[:50]
    res, dur = run_parallel(lambda i: http("POST", "/user/appointment/submit",
                                           token=make_jwt(pool[i]),
                                           body=body(pet_map[pool[i]])), 50)
    ok = sum(1 for x in res if x and x[0] == 200 and x[1].get("code") == 1)
    msgs = {}
    for x in res:
        if x and not (x[0] == 200 and x[1].get("code") == 1):
            m = str(x[1].get("msg") or x[1].get("code"))
            msgs[m] = msgs.get(m, 0) + 1
    booked, cap = sql("select booked,capacity from appointment_slot where id=1")[0]
    orders = sql("select count(*) from orders where slot_id=1 and status in (1,2,3,4)")[0][0]
    print("容量 5 / 并发 50: 成功 %d, 失败 %s, 耗时 %.0f ms" % (ok, msgs, dur * 1000))
    print("库中 booked=%s capacity=%s  有效预约单=%s" % (booked, cap, orders))

    # 同一宠物并发
    sql("delete from order_detail where order_id in (select id from orders where slot_id=1)")
    sql("delete from orders where slot_id=1")
    sql("update appointment_slot set capacity=10, booked=0 where id=1")
    pet = pet_map[uids[0]]
    res2, dur2 = run_parallel(lambda i: http("POST", "/user/appointment/submit",
                                             token=make_jwt(uids[0]),
                                             body=body(pet)), 20)
    ok2 = sum(1 for x in res2 if x and x[0] == 200 and x[1].get("code") == 1)
    msgs2 = {}
    for x in res2:
        if x and not (x[0] == 200 and x[1].get("code") == 1):
            m = str(x[1].get("msg") or x[1].get("code"))
            msgs2[m] = msgs2.get(m, 0) + 1
    cnt = sql("select count(*) from orders where pet_id=%d and status in (1,2,3,4)" % pet)[0][0]
    print("同一宠物并发 20: 成功 %d, 失败 %s, 库中该宠物有效单=%s" % (ok2, msgs2, cnt))


def test_seckill(uids):
    print("\n=== [3] 秒杀：Lua 原子扣减 / 重复购买 / 令牌桶 / 投递失败回滚 ===")
    r = Redis()
    # 活动 1：库存 20，200 并发不同用户
    sql("delete from seckill_order where activity_id=1")
    sql("update seckill_activity set stock=20, status=1 where id=1")
    r.cmd("DEL", "pet:seckill:stock:1", "pet:seckill:users:1", "pet:seckill:bucket:global")
    r.cmd("SET", "pet:seckill:stock:1", 20)

    pool = uids[:200]
    res, dur = run_parallel(lambda i: http("POST", "/user/seckill/1/grab", token=make_jwt(pool[i])), 200)
    stat = {}
    for x in res:
        if not x:
            continue
        if x[0] == 200 and x[1].get("code") == 1:
            stat["成功"] = stat.get("成功", 0) + 1
        else:
            m = str(x[1].get("msg") or x[1].get("code"))
            stat[m] = stat.get(m, 0) + 1
    stock_after = r.cmd("GET", "pet:seckill:stock:1")
    users_left = r.cmd("SCARD", "pet:seckill:users:1")
    db_orders = sql("select count(*) from seckill_order where activity_id=1")[0][0]
    print("库存 20 / 并发 200: %s" % stat)
    print("耗时 %.0f ms  Redis 剩余库存=%s 已购集合=%s  DB 订单=%s"
          % (dur * 1000, stock_after, users_left, db_orders))

    # 同一用户并发抢购（库存充足）
    sql("delete from seckill_order where activity_id=2")
    sql("update seckill_activity set stock=100, status=1 where id=2")
    r.cmd("DEL", "pet:seckill:stock:2", "pet:seckill:users:2", "pet:seckill:bucket:global")
    r.cmd("SET", "pet:seckill:stock:2", 100)
    res2, dur2 = run_parallel(lambda i: http("POST", "/user/seckill/2/grab", token=make_jwt(uids[0])), 50)
    stat2 = {}
    for x in res2:
        if not x:
            continue
        k = "成功" if (x[0] == 200 and x[1].get("code") == 1) else str(x[1].get("msg") or x[1].get("code"))
        stat2[k] = stat2.get(k, 0) + 1
    print("同一用户并发 50（库存 100）: %s, Redis 库存=%s" % (stat2, r.cmd("GET", "pet:seckill:stock:2")))

    lat = [x[2] for x in res if x and x[0] != "ERR"]
    print("抢购接口时延: p50=%.1f ms p95=%.1f ms avg=%.1f ms"
          % (pct(lat, 50), pct(lat, 95), statistics.mean(lat)))
    r.close()


if __name__ == "__main__":
    action = sys.argv[1] if len(sys.argv) > 1 else "all"
    uids, pet_map = prep(200)
    if action in ("all", "cache"):
        test_cache(uids[0])
    if action in ("all", "appointment"):
        test_appointment(uids, pet_map)
    if action in ("all", "seckill"):
        test_seckill(uids)
