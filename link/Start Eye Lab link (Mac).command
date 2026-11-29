#!/bin/bash
# Double-click to start the Eye Lab link (keep this window open while testing)
cd "$(dirname "$0")"
if ! command -v python3 >/dev/null 2>&1; then echo "Python 3 is needed: run  xcode-select --install  in Terminal, or install it from python.org"; read -n 1; exit 1; fi
python3 eyelab_link.py "$@"
