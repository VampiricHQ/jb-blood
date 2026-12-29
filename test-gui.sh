#!/usr/bin/env bash
# A separate Linux display keeps the test away from the user's active keyboard and desktop.
set -euo pipefail
cd "$(dirname "$0")"
for dep in sway Xwayland wtype; do command -v "$dep" >/dev/null; done
export XDG_RUNTIME_DIR
XDG_RUNTIME_DIR=$(mktemp -d)
unset DISPLAY WAYLAND_DISPLAY SWAYSOCK
cat > "$XDG_RUNTIME_DIR/sway.conf" <<'SWAY'
output * resolution 1600x1000
xwayland force
exec sh -c 'echo "$DISPLAY" > "$XDG_RUNTIME_DIR/xdisplay"; echo "$WAYLAND_DISPLAY" > "$XDG_RUNTIME_DIR/wayland"'
SWAY
WLR_BACKENDS=headless WLR_RENDERER=pixman WLR_LIBINPUT_NO_DEVICES=1 \
    sway -c "$XDG_RUNTIME_DIR/sway.conf" >"$XDG_RUNTIME_DIR/sway.log" 2>&1 &
screen=$!
cleanup() {
  kill "$screen" ${keyboard:+"$keyboard"} 2>/dev/null || true
  wait "$screen" 2>/dev/null || true
  rm -rf "$XDG_RUNTIME_DIR"
}
trap cleanup EXIT
for ((i=0;i<100;i++)); do
  [[ -s "$XDG_RUNTIME_DIR/wayland" ]] && break
  sleep 0.1
done
export DISPLAY WAYLAND_DISPLAY
DISPLAY=$(cat "$XDG_RUNTIME_DIR/xdisplay")
WAYLAND_DISPLAY=$(cat "$XDG_RUNTIME_DIR/wayland")
[[ "$DISPLAY" == :* && -S "$XDG_RUNTIME_DIR/$WAYLAND_DISPLAY" ]]
# A headless Wayland seat has no keyboard. Advertise one without sending keystrokes.
wtype -s 520000 &
keyboard=$!
HEADLESS=false ./test.sh
