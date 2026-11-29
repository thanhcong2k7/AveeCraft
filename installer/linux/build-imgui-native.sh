#!/usr/bin/env bash
set -euo pipefail

usage() {
    cat >&2 <<'EOF'
Usage: build-imgui-native.sh <arch: amd64|arm64|armhf|all> <output_dir> [options]

Options:
  --jni-dir <path>         Use an existing imgui-binding/build/jni directory (skip git/gradle)
  --prepare-only <dir>     Clone imgui-java, generate JNI sources into <dir>, and exit
  --imgui-version <ver>    imgui-java git tag without leading 'v' (default: 1.87.7)
  --max-glibc <ver>        Fail if any GLIBC_<ver> symbol exceeds this version (e.g. 2.31)
EOF
    exit 2
}

if [ "$#" -lt 2 ]; then
    usage
fi

TARGET_ARCH="$1"
OUT_DIR="$2"
shift 2

IMGUI_VERSION="1.87.7"
JNI_DIR=""
PREPARE_ONLY_DIR=""
MAX_GLIBC=""

while [ "$#" -gt 0 ]; do
    case "$1" in
        --jni-dir)
            JNI_DIR="$2"; shift 2 ;;
        --prepare-only)
            PREPARE_ONLY_DIR="$2"; shift 2 ;;
        --imgui-version)
            IMGUI_VERSION="$2"; shift 2 ;;
        --max-glibc)
            MAX_GLIBC="$2"; shift 2 ;;
        -h|--help)
            usage ;;
        *)
            echo "Unknown option: $1" >&2
            usage ;;
    esac
done

case "${TARGET_ARCH}" in
    amd64|arm64|armhf|all) ;;
    *)
        echo "Unsupported target architecture: ${TARGET_ARCH}" >&2
        exit 2 ;;
esac

TMP_ROOT=""
cleanup() {
    if [ -n "${TMP_ROOT}" ] && [ -d "${TMP_ROOT}" ]; then
        rm -rf "${TMP_ROOT}"
    fi
}
trap cleanup EXIT

prepare_jni_sources() {
    local dest_jni="$1"
    local work_clone="${TMP_ROOT}/imgui-java"
    echo "==> Cloning SpaiR/imgui-java v${IMGUI_VERSION} (non-recursive shallow submodules)"
    git clone --depth 1 --branch "v${IMGUI_VERSION}" https://github.com/SpaiR/imgui-java.git "${work_clone}"
    git -C "${work_clone}" submodule update --init --depth 1

    # Skip host ant + gcc compilation/packing; we cross-compile inside Ubuntu 20.04 instead.
    local gen_groovy="${work_clone}/buildSrc/src/main/groovy/tool/generator/GenerateLibs.groovy"
    if ! grep -q 'new AntScriptGenerator().generate(buildConfig, buildTargets)' "${gen_groovy}"; then
        echo "Expected AntScriptGenerator line not found in ${gen_groovy}" >&2
        exit 1
    fi
    sed -i '/new AntScriptGenerator().generate(buildConfig, buildTargets)/a\        return' "${gen_groovy}"

    echo "==> Generating JNI C++ sources via Gradle :imgui-binding:generateLibs (prepare only)"
    (cd "${work_clone}" && chmod +x gradlew && ./gradlew --no-daemon :imgui-binding:generateLibs -Denvs=linux -Dlocal)
    mkdir -p "${dest_jni}"
    cp -a "${work_clone}/imgui-binding/build/jni/." "${dest_jni}/"
    if [ ! -d "${dest_jni}/jni-headers/linux" ]; then
        echo "Failed to populate ${dest_jni}/jni-headers/linux" >&2
        exit 1
    fi
}

if [ -n "${PREPARE_ONLY_DIR}" ]; then
    TMP_ROOT="$(mktemp -d)"
    prepare_jni_sources "${PREPARE_ONLY_DIR}"
    echo "==> JNI sources prepared at ${PREPARE_ONLY_DIR}"
    exit 0
fi

if [ -z "${JNI_DIR}" ]; then
    TMP_ROOT="$(mktemp -d)"
    JNI_DIR="${TMP_ROOT}/jni"
    prepare_jni_sources "${JNI_DIR}"
fi

if [ ! -d "${JNI_DIR}/jni-headers/linux" ]; then
    echo "Invalid --jni-dir (missing jni-headers/linux): ${JNI_DIR}" >&2
    exit 1
fi

verify_elf() {
    local so_file="$1"
    local expected_machine="$2"
    local machine
    machine="$(readelf -h "${so_file}" | awk -F: '/Machine:/{gsub(/^[ \t]+/, "", $2); print $2}')"
    if [ "${machine}" != "${expected_machine}" ]; then
        echo "ELF Machine mismatch for ${so_file}: expected '${expected_machine}', got '${machine}'" >&2
        return 1
    fi

    echo "    ELF Machine: ${machine}"
    echo "    DT_NEEDED:"
    readelf -d "${so_file}" | grep NEEDED | sed 's/^/      /' || true

    local glibc_syms
    glibc_syms="$(readelf -V "${so_file}" | grep -oE 'GLIBC_[0-9]+\.[0-9]+(\.[0-9]+)?' | sort -uV || true)"
    if [ -n "${glibc_syms}" ]; then
        local highest
        highest="$(printf '%s\n' "${glibc_syms}" | tail -n 1 | sed 's/^GLIBC_//')"
        echo "    Highest GLIBC symbol: GLIBC_${highest}"
        if [ -n "${MAX_GLIBC}" ]; then
            if [ "$(printf '%s\n%s\n' "${highest}" "${MAX_GLIBC}" | sort -V | tail -n 1)" != "${MAX_GLIBC}" ]; then
                echo "GLIBC_${highest} exceeds maximum allowed GLIBC_${MAX_GLIBC} in ${so_file}" >&2
                return 1
            fi
        fi
    fi
}

compile_arch() {
    local arch="$1"
    local cc cxx stripper expected_machine cflags link_flags use_memcpy_wrap
    case "${arch}" in
        amd64)
            cc="gcc"
            cxx="g++"
            stripper="strip"
            expected_machine="Advanced Micro Devices X86-64"
            cflags="-O2 -fPIC -m64 -mfpmath=sse -msse -fmessage-length=0"
            link_flags="-shared -m64 -Wl,-wrap,memcpy -static-libgcc -static-libstdc++"
            use_memcpy_wrap=1
            ;;
        arm64)
            cc="aarch64-linux-gnu-gcc"
            cxx="aarch64-linux-gnu-g++"
            stripper="aarch64-linux-gnu-strip"
            expected_machine="AArch64"
            cflags="-O2 -fPIC -fmessage-length=0"
            link_flags="-shared -static-libgcc -static-libstdc++"
            use_memcpy_wrap=0
            ;;
        armhf)
            cc="arm-linux-gnueabihf-gcc"
            cxx="arm-linux-gnueabihf-g++"
            stripper="arm-linux-gnueabihf-strip"
            expected_machine="ARM"
            cflags="-O2 -fPIC -fmessage-length=0"
            link_flags="-shared -static-libgcc -static-libstdc++"
            use_memcpy_wrap=0
            ;;
    esac

    for tool in "${cxx}" "${stripper}"; do
        if ! command -v "${tool}" >/dev/null 2>&1; then
            echo "Required tool not found: ${tool}" >&2
            exit 1
        fi
    done

    local obj_dir out_sub out_so jobs
    obj_dir="$(mktemp -d)"
    out_sub="${OUT_DIR}/${arch}"
    out_so="${out_sub}/libimgui-java64.so"
    mkdir -p "${out_sub}"
    jobs="$(nproc 2>/dev/null || echo 4)"

    echo "==> Compiling imgui-java ${IMGUI_VERSION} for ${arch} using ${cxx} (-j${jobs})"
    (
        cd "${JNI_DIR}"
        find . -maxdepth 4 -name "*.cpp" -print0 \
            | xargs -0 -n 1 -P "${jobs}" -I{} sh -c '
                src="$1"
                obj="'"${obj_dir}"'/$(echo "${src#./}" | tr "/" "_").o"
                exec '"${cxx}"' -c '"${cflags}"' -Ijni-headers -Ijni-headers/linux -I. "$src" -o "$obj"
            ' _ {}
        if [ "${use_memcpy_wrap}" -eq 1 ] && [ -f "memcpy_wrap.c" ]; then
            "${cc}" -c ${cflags} -Ijni-headers -Ijni-headers/linux -I. memcpy_wrap.c -o "${obj_dir}/memcpy_wrap.c.o"
        fi
    )

    # Link all compiled object files into libimgui-java64.so
    # shellcheck disable=SC2086
    "${cxx}" ${link_flags} -o "${out_so}" "${obj_dir}"/*.o
    "${stripper}" --strip-unneeded "${out_so}"
    rm -rf "${obj_dir}"

    verify_elf "${out_so}" "${expected_machine}"
    ls -lh "${out_so}"
}

if [ "${TARGET_ARCH}" = "all" ]; then
    for a in amd64 arm64 armhf; do
        compile_arch "${a}"
    done
else
    compile_arch "${TARGET_ARCH}"
fi
