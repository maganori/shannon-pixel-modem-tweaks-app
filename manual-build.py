#!/usr/bin/env python3
"""Manual APK build (Gradle daemon sockets are blocked in this VM).
aapt2 compile/link -> kotlinc (compose+parcelize plugins) -> d8 -> zipalign -> apksign."""
import os, shutil, subprocess, sys, zipfile
from pathlib import Path

HOME = Path.home()
APP = HOME / "workspace/projects/shannon-tweaks-extended/app"
DEPS = HOME / "workspace/tools/maven-deps"
SDK = HOME / "workspace/tools/sdk-merged"
BT = SDK / "build-tools/36.1.0"
ANDROID_JAR = SDK / "platforms/android-34/android.jar"
WORK = Path("/tmp/manual-build")
JAVA = HOME / "workspace/tools/android-toolchain/jdk17/bin/java"
env = dict(os.environ, JAVA_HOME=str(HOME / "workspace/tools/android-toolchain/jdk17"),
           PATH=str(HOME / "workspace/tools/android-toolchain/jdk17/bin") + ":" + os.environ.get("PATH", ""))

def run(cmd, **kw):
    print("+", " ".join(str(c) for c in cmd)[:300], flush=True)
    r = subprocess.run([str(c) for c in cmd], env=env, **kw)
    if r.returncode != 0:
        print("FAILED rc=", r.returncode)
        sys.exit(r.returncode)
    return r

if WORK.exists():
    shutil.rmtree(WORK)
(WORK / "libs").mkdir(parents=True)
(WORK / "res-compiled").mkdir()

# 1. Extract AARs
lib_jars = []
res_dirs = []
for f in sorted(DEPS.iterdir()):
    if f.suffix == ".aar":
        dest = WORK / "libs" / f.stem
        dest.mkdir()
        with zipfile.ZipFile(f) as z:
            z.extractall(dest)
        if (dest / "classes.jar").exists():
            lib_jars.append(dest / "classes.jar")
        # nested jars in libs/
        for jar in (dest / "libs").glob("*.jar") if (dest / "libs").exists() else []:
            lib_jars.append(jar)
        if (dest / "res").exists():
            res_dirs.append(dest / "res")
    elif f.suffix == ".jar":
        lib_jars.append(f)
# Dedupe: same artifact at multiple versions -> keep highest (lexicographic-ish)
import re as _re
def _ver_key(name):
    m = _re.search(r"__(\d[\d.]*)", name)
    return tuple(int(x) for x in m.group(1).split(".")) if m else (0,)
_best = {}
for _j in lib_jars:
    _key = _re.sub(r"__\d[\d.]*.*$", "", _j.parent.name if _j.name == "classes.jar" else _j.stem)
    if _key not in _best or _ver_key(_j.parent.name + _j.stem) > _ver_key(_best[_key].parent.name + _best[_key].stem):
        _best[_key] = _j
lib_jars = sorted(_best.values())
_exclude = ("collection-ktx", "lifecycle-common-java8", 
            "kotlin-stdlib-jdk7", "kotlin-stdlib-jdk8", "atomicfu__")
lib_jars = [j for j in lib_jars if not any(x in (j.parent.name + j.name) for x in _exclude)]
print(f"{len(lib_jars)} lib jars, {len(res_dirs)} res dirs")

# 2. aapt2 compile resources (app + libs)
flats = []
app_res = APP / "app/src/main/res"
for i, res in enumerate([app_res] + res_dirs):
    out = WORK / "res-compiled" / f"res{i}.zip"
    run([BT / "aapt2", "compile", "--dir", res, "-o", out])
    flats.append(out)

# 3. Manifest with package/version (normally injected by AGP)
manifest = (APP / "app/src/main/AndroidManifest.xml").read_text()
manifest = manifest.replace(
    '<manifest xmlns:android="http://schemas.android.com/apk/res/android">',
    '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
    'package="dev.davwheat.shannonmodemtweaks" '
    'android:versionCode="2026122001" android:versionName="0.2.3+phase01">\n'
    '    <uses-sdk android:minSdkVersion="31" android:targetSdkVersion="34" />',
)
(WORK / "AndroidManifest.xml").write_text(manifest)

# 4. aapt2 link -> resources APK + R.java
# --extra-packages: also generate R.java for library packages.
# Without it, nonTransitiveRClass libraries (e.g.
# androidx.customview.poolingcontainer) crash at startup with
# NoClassDefFoundError: .../R$id (observed 2026-12-20).
import xml.etree.ElementTree as _ET
_lib_pkgs = []
for _d in sorted((WORK / "libs").iterdir()):
    _mf = _d / "AndroidManifest.xml"
    if _mf.exists():
        try:
            _pkg = _ET.parse(_mf).getroot().get("package")
        except Exception:
            _pkg = None
        if _pkg and _pkg != "dev.davwheat.shannonmodemtweaks" and _pkg not in _lib_pkgs:
            _lib_pkgs.append(_pkg)
print(f"{len(_lib_pkgs)} library packages for R generation")
_assets = APP / "app/src/main/assets"
run([BT / "aapt2", "link", "-o", WORK / "resources.apk",
     "-I", ANDROID_JAR, "--manifest", WORK / "AndroidManifest.xml",
     *(["-A", _assets] if _assets.exists() else []),
     "--java", WORK / "gen", "--auto-add-overlay",
     "--extra-packages", ":".join(_lib_pkgs)] + flats)

# 5. Compile Kotlin sources + R.java
sources = sorted(str(p) for p in (APP / "app/src/main/java").rglob("*.kt"))
r_java = [str(p) for p in (WORK / "gen").rglob("R.java")]
cp = ":".join([str(ANDROID_JAR), str(HOME / "workspace/tools/kotlinc-1.9.24/lib/parcelize-runtime.jar")] + [str(j) for j in lib_jars])
run([HOME / "workspace/tools/kotlinc-1.9.24/bin/kotlinc", "-J-Xmx640m",
     "-cp", cp, "-d", WORK / "classes",
     "-Xplugin=" + str(HOME / "workspace/tools/compose-compiler.jar"),
     "-Xplugin=" + str(HOME / "workspace/tools/kotlinc-1.9.24/lib/parcelize-compiler.jar"),
     "-P", "plugin:androidx.compose.compiler.plugins.kotlin:suppressKotlinVersionCompatibilityCheck=true",
     ] + sources + r_java)

# 5b. Compile R.java files with javac: kotlinc reads .java for symbols
# but does not emit bytecode for them, so library R classes would be
# missing at runtime (NoClassDefFoundError .../R$id, 2026-12-20).
if r_java:
    run([HOME / "workspace/tools/android-toolchain/jdk17/bin/javac",
         "-cp", str(ANDROID_JAR), "-d", WORK / "classes"] + r_java)

(WORK / "dex").mkdir(exist_ok=True)
# 6. d8 dex (app classes + lib jars, excluding android.jar)
with zipfile.ZipFile(WORK / "app-classes.jar", "w", zipfile.ZIP_DEFLATED) as z:
    for f in (WORK / "classes").rglob("*"):
        if f.is_file():
            z.write(f, f.relative_to(WORK / "classes"))
dex_inputs = [WORK / "app-classes.jar",
              HOME / "workspace/tools/kotlinc-1.9.24/lib/parcelize-runtime.jar"] + lib_jars
run([BT / "d8", "--lib", ANDROID_JAR, "--min-api", "31",
     "--output", WORK / "dex"] + dex_inputs)

# 7. Assemble APK: resources.apk + classes*.dex
unsigned = WORK / "unsigned.apk"
shutil.copy(WORK / "resources.apk", unsigned)
with zipfile.ZipFile(unsigned, "a", zipfile.ZIP_DEFLATED) as z:
    for dex in sorted((WORK / "dex").glob("classes*.dex")):
        z.write(dex, dex.name)

# 8. zipalign + debug sign
run([BT / "zipalign", "-f", "4", unsigned, WORK / "aligned.apk"])
keystore = HOME / "workspace/tools/android-toolchain/debug.keystore"
if not keystore.exists():
    run([HOME / "workspace/tools/android-toolchain/jdk17/bin/keytool", "-genkeypair", "-v",
         "-keystore", keystore, "-storepass", "android", "-alias", "androiddebugkey",
         "-keypass", "android", "-keyalg", "RSA", "-keysize", "2048",
         "-validity", "10000", "-dname", "CN=Android Debug,O=Android,C=US"])
out_apk = APP.parent / "shannon-tweaks-phase01-debug.apk"
run([BT / "apksigner", "sign", "--ks", keystore, "--ks-pass", "pass:android",
     "--key-pass", "pass:android", "--out", out_apk, WORK / "aligned.apk"])
run([BT / "apksigner", "verify", "--print-certs", out_apk])
print("APK:", out_apk, out_apk.stat().st_size, "bytes")
