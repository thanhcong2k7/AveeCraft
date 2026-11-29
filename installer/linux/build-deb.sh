#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -lt 5 ]; then
    echo "Usage: $0 <deb_arch> <version> <jars_dir> <imgui_so_path_or_-> <output_deb_path> [icon_png]" >&2
    exit 2
fi

DEB_ARCH="$1"
RAW_VERSION="$2"
JARS_DIR="$3"
IMGUI_SO="$4"
OUT_DEB="$5"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
ICON_PNG="${6:-${REPO_ROOT}/src/main/resources/drawable/aveecraft.png}"

case "${DEB_ARCH}" in
    amd64|arm64|armhf) ;;
    *)
        echo "Unsupported Debian architecture: ${DEB_ARCH} (expected amd64, arm64, or armhf)" >&2
        exit 2
        ;;
esac

if [ ! -d "${JARS_DIR}" ]; then
    echo "Jars directory not found: ${JARS_DIR}" >&2
    exit 1
fi
if [ ! -f "${ICON_PNG}" ]; then
    echo "Icon PNG not found: ${ICON_PNG}" >&2
    exit 1
fi

# Sanitize upstream tag/version (e.g. v1.2.101.2a01 -> 1.2.101.2a01) to a valid Debian Version
DEB_VERSION="$(printf '%s' "${RAW_VERSION}" | sed -E 's/^[vV]//; s/[^0-9A-Za-z.+:~-]+/./g; s/^\.+//; s/\.+$//')"
if ! printf '%s' "${DEB_VERSION}" | grep -qE '^[0-9]'; then
    DEB_VERSION="1.0.0~${DEB_VERSION:-dev}"
fi

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "${WORK_DIR}"' EXIT
PKG_ROOT="${WORK_DIR}/aveecraft_${DEB_VERSION}_${DEB_ARCH}"

mkdir -p \
    "${PKG_ROOT}/DEBIAN" \
    "${PKG_ROOT}/usr/bin" \
    "${PKG_ROOT}/usr/share/aveecraft/lib" \
    "${PKG_ROOT}/usr/share/applications" \
    "${PKG_ROOT}/usr/share/icons/hicolor/256x256/apps"

# Copy Java libraries only (explicitly exclude any bundled ffmpeg binaries or native helper folders)
JAR_COUNT=0
while IFS= read -r -d '' jar_file; do
    cp "${jar_file}" "${PKG_ROOT}/usr/share/aveecraft/lib/"
    chmod 0644 "${PKG_ROOT}/usr/share/aveecraft/lib/$(basename "${jar_file}")"
    JAR_COUNT=$((JAR_COUNT + 1))
done < <(find "${JARS_DIR}" -maxdepth 1 -type f -name "*.jar" -print0)

if [ "${JAR_COUNT}" -eq 0 ]; then
    echo "No .jar files found in ${JARS_DIR}" >&2
    exit 1
fi

if [ "${IMGUI_SO}" != "-" ] && [ -n "${IMGUI_SO}" ]; then
    if [ ! -f "${IMGUI_SO}" ]; then
        echo "Specified ImGui native library not found: ${IMGUI_SO}" >&2
        exit 1
    fi
    mkdir -p "${PKG_ROOT}/usr/lib/aveecraft"
    cp "${IMGUI_SO}" "${PKG_ROOT}/usr/lib/aveecraft/libimgui-java64.so"
    chmod 0755 "${PKG_ROOT}/usr/lib/aveecraft/libimgui-java64.so"
fi

cat > "${PKG_ROOT}/usr/bin/aveecraft" <<'EOF'
#!/bin/sh
set -e
JAVA_BIN="${AVEECRAFT_JAVA:-java}"
IMGUI_OPT=""
if [ -f "/usr/lib/aveecraft/libimgui-java64.so" ]; then
  IMGUI_OPT="-Dimgui.library.path=/usr/lib/aveecraft"
fi

if [ -n "${AVEECRAFT_JAVA_OPTS:-}" ]; then
  # shellcheck disable=SC2086
  exec "$JAVA_BIN" \
    $AVEECRAFT_JAVA_OPTS \
    $IMGUI_OPT \
    -Djpackage.app-path=/usr/bin/aveecraft \
    -cp "/usr/share/aveecraft/lib/*" \
    com.daaw.avee.editor.AveeEditorApp "$@"
fi

MEM_KB="$(awk '/^MemTotal:/ {print $2; exit}' /proc/meminfo 2>/dev/null || echo 2097152)"
MEM_MB=$((MEM_KB / 1024))
MAX_CAP=2048
case "$(uname -m 2>/dev/null || echo x86_64)" in
  arm*|i?86) MAX_CAP=1024 ;;
esac
MAX_MB=$((MEM_MB * 55 / 100))
[ "$MAX_MB" -gt "$MAX_CAP" ] && MAX_MB="$MAX_CAP"
[ "$MAX_MB" -lt 256 ] && MAX_MB=256
MIN_MB=$((MAX_MB / 2))
[ "$MIN_MB" -gt 256 ] && MIN_MB=256
[ "$MIN_MB" -lt 64 ] && MIN_MB=64

exec "$JAVA_BIN" \
  "-Xms${MIN_MB}m" \
  "-Xmx${MAX_MB}m" \
  $IMGUI_OPT \
  -Djpackage.app-path=/usr/bin/aveecraft \
  -cp "/usr/share/aveecraft/lib/*" \
  com.daaw.avee.editor.AveeEditorApp "$@"
EOF
chmod 0755 "${PKG_ROOT}/usr/bin/aveecraft"

cp "${ICON_PNG}" "${PKG_ROOT}/usr/share/icons/hicolor/256x256/apps/aveecraft.png"
chmod 0644 "${PKG_ROOT}/usr/share/icons/hicolor/256x256/apps/aveecraft.png"

cat > "${PKG_ROOT}/usr/share/applications/aveecraft.desktop" <<'EOF'
[Desktop Entry]
Name=AveeCraft
Comment=Desktop Audio Visualizer Editor & GPU Video Exporter
Exec=/usr/bin/aveecraft %f
Icon=aveecraft
Terminal=false
Type=Application
Categories=AudioVideo;Audio;Video;
StartupNotify=true
EOF
chmod 0644 "${PKG_ROOT}/usr/share/applications/aveecraft.desktop"

INSTALLED_KB="$(du -sk "${PKG_ROOT}/usr" | awk '{print $1}')"

cat > "${PKG_ROOT}/DEBIAN/control" <<EOF
Package: aveecraft
Version: ${DEB_VERSION}
Section: video
Priority: optional
Architecture: ${DEB_ARCH}
Maintainer: AveeCraft <noreply@github.com>
Installed-Size: ${INSTALLED_KB}
Depends: openjdk-17-jre | openjdk-21-jre | temurin-17-jre | temurin-21-jre | bellsoft-java17-runtime | bellsoft-java21-runtime | java17-runtime | java21-runtime, ffmpeg, libgl1, libx11-6, libxrandr2, libxinerama1, libxcursor1, libxi6, libasound2t64 | libasound2
Recommends: zenity | kdialog, xvfb, libgl1-mesa-dri
Description: AveeCraft Desktop Audio Visualizer Editor & GPU Video Exporter
 Audio-reactive visualizer editor, live OpenGL preview, headless render server,
 and FFmpeg video exporter (uses system Java 17+ runtime and system FFmpeg).
EOF
chmod 0644 "${PKG_ROOT}/DEBIAN/control"

mkdir -p "$(dirname "${OUT_DEB}")"
chmod 0755 "${PKG_ROOT}/DEBIAN"
fakeroot dpkg-deb -Zxz --build "${PKG_ROOT}" "${OUT_DEB}"
echo "Built Debian package: ${OUT_DEB} (jars=${JAR_COUNT}, arch=${DEB_ARCH}, version=${DEB_VERSION})"
