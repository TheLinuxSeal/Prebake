#!/usr/bin/env bash
# Runs a command on a private, headless X display, for starting the client without a screen (CI, SSH sessions).
#
#   scripts/with-headless-display.sh <command> [args...]
#
# Starts TigerVNC's Xvnc (OpenGL and Vulkan then come from Mesa's software renderers, llvmpipe and lavapipe),
# runs the command with DISPLAY and XAUTHORITY set, and stops the server when the command exits. Only this user can
# connect: X clients need the generated cookie, and the VNC port is a Unix socket with mode 0600 instead of TCP.
# To watch: vncviewer "$PREBAKE_DISPLAY_DIR/vnc.sock" (the path is printed on start; needs a viewer with Unix
# socket support).
#
# PREBAKE_DISPLAY_SIZE (default 1280x720) sets the screen size.
set -euo pipefail

[ "$#" -ge 1 ] || { echo "usage: $0 <command> [args...]" >&2; exit 2; }

for tool in Xvnc xauth mcookie xdpyinfo; do
  command -v "$tool" >/dev/null || { echo "missing required tool: $tool (TigerVNC server, xauth, x11-utils)" >&2; exit 1; }
done

state=$(mktemp -d "${TMPDIR:-/tmp}/prebake-display.XXXXXX")
chmod 700 "$state"
export XAUTHORITY="$state/Xauthority"

display=
for n in $(seq 90 199); do
  if [ ! -e "/tmp/.X11-unix/X$n" ] && [ ! -e "/tmp/.X$n-lock" ]; then display=$n; break; fi
done
[ -n "$display" ] || { echo "no free X display number in 90-199" >&2; exit 1; }

: >"$XAUTHORITY"
xauth -q add ":$display" . "$(mcookie)"

Xvnc ":$display" -auth "$XAUTHORITY" -geometry "${PREBAKE_DISPLAY_SIZE:-1280x720}" -depth 24 \
  -rfbunixpath "$state/vnc.sock" -rfbunixmode 0600 -SecurityTypes None -nolisten tcp -desktop prebake \
  >"$state/Xvnc.log" 2>&1 &
server=$!

cleanup() {
  kill "$server" 2>/dev/null || true
  wait "$server" 2>/dev/null || true
  rm -rf "$state"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

export DISPLAY=":$display"

for _ in $(seq 1 100); do
  xdpyinfo >/dev/null 2>&1 && break
  kill -0 "$server" 2>/dev/null || { echo "Xvnc failed to start:" >&2; cat "$state/Xvnc.log" >&2; exit 1; }
  sleep 0.1
done

xdpyinfo >/dev/null 2>&1 || { echo "Xvnc did not come up:" >&2; cat "$state/Xvnc.log" >&2; exit 1; }

export PREBAKE_DISPLAY_DIR="$state"
echo "[headless display $DISPLAY; VNC socket $state/vnc.sock]" >&2

status=0
"$@" || status=$?
exit "$status"
