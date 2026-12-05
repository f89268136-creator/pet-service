#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""为 JMeter 准备登录态：复用 bench.py 的用户与令牌逻辑，令牌只落文件不打印。"""
import sys
sys.path.insert(0, r"C:\Users\戚旺\Downloads\cangqiong_complete-master\pet-service\docs\bench")

import bench

uids, _ = bench.prep(200)
uid = uids[0]
token = bench.make_jwt(uid)

r = bench.Redis()
ok = r.cmd("GET", "pet:login:token:%d" % uid) == token
r.close()

status, body, cost = bench.http("GET", "/user/service-item/list?categoryId=1", token=token)
code = body.get("code") if isinstance(body, dict) else None
print("uid=%d redis_ok=%s http=%s code=%s cost=%.1fms" % (uid, ok, status, code, cost))

with open(r"C:\pet-e2e\jmeter\token.txt", "w", encoding="utf-8") as f:
    f.write(token)
print("token written, len=%d" % len(token))
