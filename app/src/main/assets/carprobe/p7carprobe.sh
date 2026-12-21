#!/system/bin/sh
# P7Show car-data probe launcher (run as shell via adbd; not an APK, not a service).
# Usage: sh /data/local/tmp/p7carprobe/p7carprobe.sh [port]
DIR=/data/local/tmp/p7carprobe
JAR=$DIR/carprobe.jar
LOG=$DIR/probe.log
PIDF=$DIR/agent.pid
PORT=${1:-17666}

if [ -f "$PIDF" ]; then
  OLD=$(cat "$PIDF" 2>/dev/null)
  if [ -n "$OLD" ] && kill -0 "$OLD" 2>/dev/null; then
    echo "already_running $OLD"
    exit 0
  fi
  rm -f "$PIDF"
fi

if [ ! -f "$JAR" ]; then
  echo "missing_jar"
  exit 2
fi

if [ -f "$LOG" ]; then
  SZ=$(stat -c %s "$LOG" 2>/dev/null)
  if [ -n "$SZ" ] && [ "$SZ" -gt 2000000 ]; then
    mv "$LOG" "$LOG.1"
  fi
fi

PROPS=""
if [ -f "$DIR/props.txt" ]; then
  PROPS="--props $DIR/props.txt"
fi

CP=$JAR
if [ -f /system/framework/android.car.jar ]; then
  CP=$JAR:/system/framework/android.car.jar
fi

setsid app_process -Djava.class.path=$CP /system/bin cp.Probe --port $PORT --period 1000 --pid $PIDF $PROPS </dev/null >>"$LOG" 2>&1 &
sleep 1

if [ -f "$PIDF" ]; then
  echo "started $(cat $PIDF)"
else
  echo "start_failed"
  tail -n 20 "$LOG" 2>/dev/null
fi
