#!/bin/sh
# Amoo 通道看门狗：转发进程挂了就拉起来
while true; do
  if ! curl -s -m 4 http://127.0.0.1:8688/health >/dev/null 2>&1; then
    (setsid nohup python3 -u /root/abus.py >>/root/abus.log 2>&1 </dev/null &)
    sleep 3
  fi
  sleep 15
done
