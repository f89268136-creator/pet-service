#!/bin/bash
# 阶梯加压：按传入的线程数依次运行，每档 45s，ramp 10s
# 用法：JM=/path/to/jmeter/bin OUT=/path/to/out bash run_steps.sh 50 100 200
JM="${JM:-/c/pet-e2e/apache-jmeter-5.6.3/bin}"
OUT="${OUT:-/c/pet-e2e/jmeter}"
TOKEN=$(cat "$OUT/token.txt")
cd "$JM" || exit 1
for N in "$@"; do
  rm -f "$OUT/step_$N.jtl"
  java -Xms1g -Xmx2g -XX:+UseG1GC -jar ApacheJMeter.jar -n \
    -t "$OUT/step.jmx" -Jthreads="$N" -Jramp=10 -Jduration=45 \
    -Jtoken="$TOKEN" -l "$OUT/step_$N.jtl" -j "$OUT/log_$N.log" > /dev/null 2>&1
  echo "step $N done, rows=$(wc -l < "$OUT/step_$N.jtl")"
done
