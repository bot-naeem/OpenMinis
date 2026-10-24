#!/usr/bin/env bash
#
# Make sherpa-onnx's JNI loadable against the ONNX Runtime the app ships.
#
# ## The problem
#
# The APK contains two prebuilt native components that both link against
# `libonnxruntime.so`:
#
#   libsherpa-onnx-jni.so          needs OrtGetApiBase, versioned
#   libRealtimeCutVadLibrary.so   needs OrtGetApiBase, versioned
#
# The onnxruntime in the APK comes from
# com.github.helloooideeeeea:RealTimeCutVADLibraryForAndroid:1.0.5. The VAD
# binds to it, the sherpa JNI does not, and the result is:
#
#   dlopen failed: cannot locate symbol "OrtGetApiBase"
#   referenced by ".../lib/arm64/libsherpa-onnx-jni.so"
#
# which surfaces as the recogniser never initialising:
#
#   E SherpaASR: Failed to initialize OfflineRecognizer: dlopen failed: ...
#
# Preloading libonnxruntime.so first (as the engine does) does not help: this
# is a version-binding problem, not a load-order one.
#
# ## The fix
#
# Drop the version requirement on the OrtGetApiBase import, i.e. set its entry
# in .gnu.version to 1 ("global") instead of pointing at the .gnu.version_r
# entry for the onnxruntime version. The linker then accepts the definition
# the provider does export (OrtGetApiBase@@VERS_1.20.0).
#
# This is safe because OrtGetApiBase is the ONLY ONNX symbol the sherpa JNI
# imports — every other call goes through the OrtApi table it returns, and ORT
# negotiates that table at runtime via GetApi(version), keeping every
# historical API version alive. A caller built against 1.17.1 gets exactly the
# 1.17-shaped table it was compiled for, served by the 1.20 runtime.
#
# The change is one 2-byte entry per ABI, in .gnu.version. Nothing else in the
# file is touched.
#
# ## Verifying it
#
#   adb shell su -c '/system/bin/linker64 --list <path-to>/libsherpa-onnx-jni.so'
#
# must not report "cannot locate symbol". That works without the app running,
# which makes this the fastest way to test a change.
#
# Idempotent: re-running on an already-patched AAR is a no-op.
#
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
AAR="${1:-$REPO_ROOT/src/android/app/libs/lib-sherpa-onnx.aar}"

if [ ! -f "$AAR" ]; then
  echo "error: AAR not found: $AAR" >&2
  exit 1
fi

python3 - "$AAR" <<'PY'
import io, struct, sys, zipfile

aar = sys.argv[1]
SHT_DYNSYM = 11
SHT_GNU_VERSYM = 0x6fffffff
TARGET = "OrtGetApiBase"
GLOBAL_VERSION = 1


def sections(data):
    """Yield (index, name, sh_type, sh_offset, sh_size, sh_entsize, sh_link)."""
    assert data[:4] == b"\x7fELF", "not an ELF file"
    is64 = data[4] == 2  # EI_CLASS: 1 = 32-bit, 2 = 64-bit

    if is64:
        e_shoff, = struct.unpack_from("<Q", data, 0x28)
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", data, 0x3A)
        sh_fmt = "<IIQQQQIIQQ"
    else:
        e_shoff, = struct.unpack_from("<I", data, 0x20)
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", data, 0x2E)
        sh_fmt = "<IIIIIIIIII"

    raw = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_name, sh_type = struct.unpack_from("<II", data, off)
        # sh_offset/sh_size sit at 0x10/0x14 in ELF32 and 0x18/0x20 in ELF64;
        # sh_link at 0x18 / 0x28; sh_entsize at 0x24 / 0x38.
        if is64:
            sh_offset, sh_size = struct.unpack_from("<QQ", data, off + 0x18)
            sh_link, = struct.unpack_from("<I", data, off + 0x28)
            sh_entsize, = struct.unpack_from("<Q", data, off + 0x38)
        else:
            sh_offset, sh_size = struct.unpack_from("<II", data, off + 0x10)
            sh_link, = struct.unpack_from("<I", data, off + 0x18)
            sh_entsize, = struct.unpack_from("<I", data, off + 0x24)
        raw.append((sh_name, sh_type, sh_offset, sh_size, sh_entsize, sh_link))

    strtab_off = raw[e_shstrndx][2]
    out = []
    for i, (sh_name, sh_type, sh_offset, sh_size, sh_entsize, sh_link) in enumerate(raw):
        end = data.index(b"\0", strtab_off + sh_name)
        name = data[strtab_off + sh_name:end].decode()
        out.append((i, name, sh_type, sh_offset, sh_size, sh_entsize, sh_link))
    return out, is64


def cstr(data, off):
    end = data.index(b"\0", off)
    return data[off:end].decode()


def patch_so(blob):
    secs, is64 = sections(blob)
    by_name = {s[1]: s for s in secs}

    dynsym = by_name.get(".dynsym")
    versym = by_name.get(".gnu.version")
    if dynsym is None or versym is None:
        raise SystemExit("error: missing .dynsym/.gnu.version")

    _, _, _, dyn_off, dyn_size, dyn_entsize, dyn_link = dynsym
    _, _, _, ver_off, _ver_size, ver_entsize, _ = versym
    if ver_entsize != 2:
        raise SystemExit("error: unexpected .gnu.version entry size %d" % ver_entsize)

    dynstr_off = secs[dyn_link][3]

    idx = None
    for i in range(dyn_size // dyn_entsize):
        st_name, = struct.unpack_from("<I", blob, dyn_off + i * dyn_entsize)
        if cstr(blob, dynstr_off + st_name) == TARGET:
            idx = i
            break
    if idx is None:
        raise SystemExit("error: %s not found in .dynsym" % TARGET)

    entry_off = ver_off + idx * 2
    current = int.from_bytes(blob[entry_off:entry_off + 2], "little")
    if current == GLOBAL_VERSION:
        return None, idx, current

    out = bytearray(blob)
    out[entry_off:entry_off + 2] = GLOBAL_VERSION.to_bytes(2, "little")
    return bytes(out), idx, current


with zipfile.ZipFile(aar) as z:
    names = z.namelist()
    entries = {n: z.read(n) for n in names}

sos = sorted(n for n in names
             if n.startswith("jni/") and n.endswith("libsherpa-onnx-jni.so"))
if not sos:
    raise SystemExit("error: no libsherpa-onnx-jni.so inside %s" % aar)

patched = 0
already = 0
for name in sos:
    abi = name.split("/")[1]
    new, idx, current = patch_so(entries[name])
    if new is None:
        print("  already unversioned %-12s (dynsym #%d, versym=%d)" % (abi, idx, current))
        already += 1
        continue
    entries[name] = new
    print("  patched %-12s (dynsym #%d, versym %d -> %d)" % (abi, idx, current, GLOBAL_VERSION))
    patched += 1

if patched == 0:
    print("nothing to do: %s already imports %s without a version requirement" % (aar, TARGET))
    sys.exit(0)

buf = io.BytesIO()
with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as out:
    for n in names:
        out.writestr(n, entries[n])

with open(aar, "wb") as f:
    f.write(buf.getvalue())

print("patched %d ABI(s) in %s (%d already current)" % (patched, aar, already))
PY
