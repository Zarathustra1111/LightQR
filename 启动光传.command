#!/bin/zsh
cd -- "${0:A:h}"
for py in /Library/Frameworks/Python.framework/Versions/Current/bin/python3 /opt/homebrew/bin/python3 /usr/local/bin/python3 python3; do
    if "$py" -c 'import sys, tkinter; assert sys.version_info >= (3, 9)' 2>/dev/null; then
        exec "$py" "$PWD/send_jpeg.py" "$@"
    fi
done
echo '未找到带 Tk 的 Python 3.9+。请先安装 python.org 的 macOS 版 Python 3。'
read -k 1
