#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""对比 KEYS 与 SCAN 分批删除对并发客户端的影响。

阶段：
  1. 灌入 N 个 pet:catalog:service-item:* 的 key
  2. 后台 PING 探针持续采样，先跑一次 KEYS，再触发后台接口（走 SCAN 分批删除）
  3. 输出两种方式下探针的最大延迟、服务端耗时、删除结果
"""
import base64
import hashlib
import hmac
import json
import os
import socket
import statistics
import threading
import time
import urllib.request

HOST, PORT, DB = "127.0.0.1", 6379, 10
BASE = "http://localhost:8080"
# 与 application.yml 的 ${PET_ADMIN_JWT_SECRET:change-me-admin-jwt-secret} 保持一致；
# 若本机改过密钥，用环境变量覆盖，勿把真实密钥写进脚本
ADMIN_SECRET = os.environ.get("PET_ADMIN_JWT_SECRET", "change-me-admin-jwt-secret").encode()
PREFIX = "pet:catalog:service-item:"


class Resp:
    def __init__(self, db=DB):
        self.s = socket.create_connection((HOST, PORT), timeout=30)
        self.f = self.s.makefile("rb")
        if db:
            self.cmd("SELECT", db)

    def _enc(self, args):
        out = [b"*%d\r\n" % len(args)]
        for a in args:
            a = a if isinstance(a, bytes) else str(a).encode()
            out.append(b"$%d\r\n%s\r\n" % (len(a), a))
        return b"".join(out)

    def send(self, *args):
        self.s.sendall(self._enc(args))

    def read(self):
        line = self.f.readline().rstrip(b"\r\n")
        t, body = line[:1], line[1:]
        if t == b"+":
            return body.decode()
        if t == b"-":
            raise RuntimeError(body.decode())
        if t == b":":
            return int(body)
        if t == b"$":
            n = int(body)
            if n == -1:
                return None
            data = self.f.read(n + 2)[:-2]
            return data.decode("utf-8", "replace")
        if t == b"*":
            n = int(body)
            return None if n == -1 else [self.read() for _ in range(n)]
        raise RuntimeError("bad reply: %r" % line)

    def cmd(self, *args):
        self.send(*args)
        return self.read()

    def close(self):
        self.s.close()


def seed(n):
    c = Resp()
    batch = 1000
    for start in range(0, n, batch):
        for i in range(start, min(start + batch, n)):
            c.send("SET", PREFIX + "bench:%d" % i, "v")
        for _ in range(min(batch, n - start)):
            c.read()
    c.close()


def count_keys():
    c = Resp()
    n = c.cmd("DBSIZE")
    c.close()
    return n


def server_usec(stat_name):
    c = Resp()
    info = c.cmd("INFO", "commandstats")
    c.close()
    for line in info.splitlines():
        if line.startswith("cmdstat_" + stat_name + ":"):
            for part in line.split(","):
                if part.startswith("usec="):
                    return int(part[5:])
    return 0


class Probe(threading.Thread):
    """独立连接持续 PING，记录每次延迟，用于观察服务端被阻塞的时间。"""

    def __init__(self):
        super().__init__(daemon=True)
        self.samples = []
        self.running = True

    def run(self):
        c = Resp()
        while self.running:
            t0 = time.perf_counter()
            try:
                c.cmd("PING")
            except Exception:
                break
            self.samples.append((time.perf_counter() - t0) * 1000)
        c.close()

    def stop(self):
        self.running = False
        self.join(timeout=20)


def admin_jwt(emp_id=1):
    def b64(b):
        return base64.urlsafe_b64encode(b).rstrip(b"=")

    h = b64(json.dumps({"alg": "HS256"}, separators=(",", ":")).encode())
    p = b64(json.dumps({"empId": emp_id, "exp": 4102444800},
                       separators=(",", ":")).encode())
    sig = b64(hmac.new(ADMIN_SECRET, h + b"." + p, hashlib.sha256).digest())
    return (h + b"." + p + b"." + sig).decode()


def call_admin(path):
    req = urllib.request.Request(BASE + path, method="POST",
                                 headers={"token": admin_jwt(), "Content-Type": "application/json"})
    t0 = time.perf_counter()
    with urllib.request.urlopen(req, timeout=300) as r:
        body = r.read().decode()
    return (time.perf_counter() - t0) * 1000, body


def main():
    total = 100000
    print("灌入 %d 个 %s* key ..." % (total, PREFIX))
    seed(total)
    print("当前 dbsize = %d" % count_keys())

    # 阶段一：KEYS 全量匹配
    probe = Probe()
    probe.start()
    time.sleep(0.3)
    probe.samples.clear()
    base_usec = server_usec("keys")
    t0 = time.perf_counter()
    c = Resp()
    keys = c.cmd("KEYS", PREFIX + "*")
    wall_keys = (time.perf_counter() - t0) * 1000
    c.close()
    time.sleep(0.2)
    probe.stop()
    keys_usec = server_usec("keys") - base_usec
    keys_samples = list(probe.samples)
    print("\n[KEYS] 匹配 %d 个 key" % len(keys))
    print("  服务端阻塞时间 = %.1f ms（commandstats usec=%d）" % (keys_usec / 1000.0, keys_usec))
    print("  客户端总耗时   = %.1f ms" % wall_keys)
    if keys_samples:
        print("  并发探针 PING: max=%.1f ms  p99=%.1f ms  n=%d"
              % (max(keys_samples), sorted(keys_samples)[int(len(keys_samples) * 0.99)],
                 len(keys_samples)))

    # 阶段二：后台接口触发 SCAN 分批删除
    probe = Probe()
    probe.start()
    time.sleep(0.3)
    probe.samples.clear()
    base_scan = server_usec("scan")
    wall_scan, body = call_admin("/admin/service-item/status/0?id=1")
    time.sleep(0.2)
    probe.stop()
    scan_usec = server_usec("scan") - base_scan
    scan_samples = list(probe.samples)
    print("\n[SCAN 分批删除] 接口返回 = %s" % body)
    print("  接口总耗时     = %.1f ms" % wall_scan)
    print("  SCAN 累计服务端时间 = %.1f ms（分散在多次调用里）" % (scan_usec / 1000.0))
    if scan_samples:
        print("  并发探针 PING: max=%.1f ms  p99=%.1f ms  n=%d"
              % (max(scan_samples), sorted(scan_samples)[int(len(scan_samples) * 0.99)],
                 len(scan_samples)))

    left = count_keys()
    print("\n删除后 dbsize = %d" % left)
    c = Resp()
    remain = c.cmd("KEYS", PREFIX + "*")
    c.close()
    print("残留 %s* = %d" % (PREFIX, len(remain)))


if __name__ == "__main__":
    main()
