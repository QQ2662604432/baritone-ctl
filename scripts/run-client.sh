#!/usr/bin/env bash
# Launch the real vanilla 26.3 client + Fabric loader + Baritone + baritone-ctl,
# headless (Xvfb), auto-joining the local server and logging in offline.
#
# Prereqs on the compile machine:
#   ~/mc263 with versions/26.3.jar, libraries/, assets/ (fetch_assets.py)
#   ~/mc263/libs/fabric-loader-0.19.5.jar, intermediary-26.3.jar
#   ~/mc263/mods/ with baritone-26.3.jar + baritone-ctl-0.1.0.jar
#
# Overrides via env: MC JAVA ASSET_INDEX NAME UUID SERVER DISPLAY EXTRA_ARGS
# If the client exits complaining about an unknown launch argument (e.g.
# --quickPlayMultiplayer was renamed), drop the offending flag and use the
# xdotool fallback in 部署方案.md §6.
set -euo pipefail

MC="${MC:-$HOME/mc263}"
JAVA="${JAVA:-$HOME/jdk-25.0.5.1+2/bin/java}"
ASSET_INDEX="${ASSET_INDEX:-34}"
NAME="${NAME:-Blackfubuki}"
UUID="${UUID:-11111111-2222-3333-4444-555555555555}"
SERVER="${SERVER:-127.0.0.1:25565}"
DISPLAY="${DISPLAY:-:99}"

if ! command -v xdpyinfo >/dev/null 2>&1 || ! xdpyinfo -display "$DISPLAY" >/dev/null 2>&1; then
    echo "[run-client] starting Xvfb on $DISPLAY"
    Xvfb "$DISPLAY" -screen 0 1280x720x24 -nolisten tcp &
    sleep 1
fi
export DISPLAY
# Software GL via Mesa llvmpipe: works headless on the AMD card's host even
# though Xvfb itself cannot drive the DRM device. Verified with glxinfo.
export LIBGL_ALWAYS_SOFTWARE=1
export MESA_GL_VERSION_OVERRIDE=4.5

CP="$(find "$MC/libraries" -name '*.jar' | tr '\n' ':')$MC/libs/*:$MC/versions/26.3.jar"

echo "[run-client] gameDir=$MC  server=$SERVER  name=$NAME"
exec "$JAVA" -Xmx2G ${JVM_ARGS:-} \
    -cp "$CP" \
    net.fabricmc.loader.impl.launch.knot.KnotClient \
    --gameDir "$MC" \
    --assetsDir "$MC/assets" \
    --assetIndex "$ASSET_INDEX" \
    --username "$NAME" \
    --uuid "$UUID" \
    --accessToken 0 \
    --userType legacy \
    --version 26.3 \
    --versionType release \
    --clientVersion fabric \
    --quickPlayMultiplayer "$SERVER" \
    --framerate 20 \
    --offlineDeveloperMode \
    --width 480 --height 270 \
    ${EXTRA_ARGS:-}
