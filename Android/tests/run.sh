#!/bin/bash
# On macOS after build.sh, with a JDK on PATH.
set -euo pipefail
cd "$(dirname "$0")/.."
ZX="${ZX:-$PWD/build/core-3.5.3.jar}"
TEST="$PWD/tests"
export PYTHONPATH="$(cd .. && pwd)" PYTHONDONTWRITEBYTECODE=1
mkdir -p build
TEMP=$(mktemp -d "$PWD/build/test.XXXXXX")
javac -cp "$ZX" -d "$TEMP" src/cn/lightqr/receiver/{Receiver,Scanner,GridScanner,Chroma,FixedTile}.java tests/*.java
cd "$TEMP"
mkdir work
export CLASSPATH="$TEMP:$ZX"
java -Djava.awt.headless=true cn.lightqr.receiver.Check
python3 "$TEST/gen.py"
java cn.lightqr.receiver.Check 320 600 960
java cn.lightqr.receiver.CameraTest 320 600 960
python3 "$TEST/loop.py" | java cn.lightqr.receiver.LoopTest
python3 "$TEST/boards.py"
java cn.lightqr.receiver.GridTest
java cn.lightqr.receiver.ColorTest
