"""Build and sign the ytm-rs Android APK on Windows (arm64-v8a, or arm64-v8a + x86_64)."""
import argparse
import os
import shutil
import subprocess
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TOOLS = Path(r"C:\Users\bvy78\.gemini\antigravity\scratch\ytm-tools")
SDK = Path(os.environ.get("ANDROID_HOME") or (Path.home() / "AppData/Local/Android/Sdk"))
BUILD_TOOLS = SDK / "build-tools" / "36.0.0"
PLATFORM = SDK / "platforms" / "android-36" / "android.jar"
NDK = TOOLS / "ndk" / "android-ndk-r28c"
LLVM = NDK / "toolchains" / "llvm" / "prebuilt" / "windows-x86_64"
BIN = LLVM / "bin"
CARGO = Path.home() / ".cargo" / "bin" / "cargo.exe"
PREBUILT = TOOLS / "prebuilt"
KEYSTORE = TOOLS / "ytm-rs-release.jks"
KEY_ALIAS = "ytmrs"
KEY_PASS = "ytmrsandroid"


def find_jdk_bin() -> Path:
    javac = next((TOOLS / "jdk21").glob("*/bin/javac.exe"))
    return javac.parent


def find_libclang() -> Path | None:
    candidates = [
        LLVM / "bin" / "libclang.dll",
        LLVM / "lib" / "libclang.dll",
        TOOLS / "llvm" / "bin" / "libclang.dll",
        Path(r"C:\Program Files\LLVM\bin\libclang.dll"),
    ]
    for c in candidates:
        if c.exists():
            return c.parent
    return None


def run(cmd, env=None, cwd=None):
    print("+", " ".join(str(x) for x in cmd), flush=True)
    subprocess.run([str(x) for x in cmd], env=env, cwd=cwd, check=True)


def build(abis: list[str], out_apk: Path, skip_rust: bool = False, discord: bool = True):
    jdk_bin = find_jdk_bin()
    env = os.environ.copy()
    mingw_bins = list((TOOLS / "mingw").glob("*/bin"))
    self_contained = Path.home() / ".rustup/toolchains/stable-x86_64-pc-windows-gnu/lib/rustlib/x86_64-pc-windows-gnu/bin/self-contained"
    mingw_bin = mingw_bins[0] if mingw_bins else self_contained
    env["PATH"] = f"{Path.home() / '.cargo' / 'bin'};{mingw_bin};{self_contained};{jdk_bin};{BIN};{env.get('PATH', '')}"
    env["CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER"] = str(self_contained / "x86_64-w64-mingw32-gcc.exe")
    env["JAVA_HOME"] = str(jdk_bin.parent)
    env["ANDROID_HOME"] = str(SDK)
    env["ANDROID_NDK_HOME"] = str(NDK)

    # Configure NDK clang for Cargo + cc-rs + build.rs + bindgen
    env["CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"] = str(BIN / "aarch64-linux-android26-clang.cmd")
    env["CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER"] = str(BIN / "x86_64-linux-android26-clang.cmd")
    env["CC_aarch64_linux_android"] = str(BIN / "clang.exe")
    env["CFLAGS_aarch64_linux_android"] = "--target=aarch64-linux-android26"
    env["CXX_aarch64_linux_android"] = str(BIN / "clang++.exe")
    env["CXXFLAGS_aarch64_linux_android"] = "--target=aarch64-linux-android26"
    env["CC_x86_64_linux_android"] = str(BIN / "clang.exe")
    env["CFLAGS_x86_64_linux_android"] = "--target=x86_64-linux-android26"
    env["CXX_x86_64_linux_android"] = str(BIN / "clang++.exe")
    env["CXXFLAGS_x86_64_linux_android"] = "--target=x86_64-linux-android26"
    env["AR_aarch64_linux_android"] = str(BIN / "llvm-ar.exe")
    env["AR_x86_64_linux_android"] = str(BIN / "llvm-ar.exe")

    libclang = find_libclang()
    if libclang:
        env["LIBCLANG_PATH"] = str(libclang)
    sysroot = (LLVM / "sysroot").as_posix()
    res_dir = (LLVM / "lib/clang/19").as_posix()
    env["BINDGEN_EXTRA_CLANG_ARGS"] = f"--sysroot={sysroot} -resource-dir={res_dir}"

    abi_to_triple = {
        "arm64-v8a": "aarch64-linux-android",
        "x86_64": "x86_64-linux-android",
    }

    if not skip_rust:
        cmd = [CARGO, "build", "--locked", "--profile", "android", "--lib"]
        for abi in abis:
            cmd += ["--target", abi_to_triple[abi]]
        run(cmd, env=env, cwd=ROOT)

    out_apk = out_apk.resolve()
    out_apk.parent.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="ytm-apk-") as tmp:
        scratch = Path(tmp)
        classes = scratch / "classes"
        dex = scratch / "dex"
        apk_stage = scratch / "apk"
        classes.mkdir()
        dex.mkdir()
        apk_stage.mkdir()

        def add_lib(apk_zip, src: Path, abi: str):
            """Native libs go in stripped: debug info is useless on a phone and doubles libc++."""
            stripped = scratch / "strip" / abi / src.name
            stripped.parent.mkdir(parents=True, exist_ok=True)
            run([BIN / "llvm-strip.exe", "--strip-unneeded", "-o", stripped, src], env=env)
            apk_zip.write(stripped, f"lib/{abi}/{src.name}", compress_type=zipfile.ZIP_DEFLATED)

        # 1. Resources + R.java
        run([BUILD_TOOLS / "aapt2.exe", "compile", "--dir", ROOT / "android/res", "-o", scratch / "resources.zip"], env=env)
        run([
            BUILD_TOOLS / "aapt2.exe", "link",
            "-I", PLATFORM,
            "--manifest", ROOT / "android/AndroidManifest.xml",
            "--java", scratch,
            "-o", scratch / "base.apk",
            scratch / "resources.zip",
        ], env=env)

        # 2. Compile Java -> classes -> DEX
        java_sources = sorted(
            list((ROOT / "android/src").rglob("*.java"))
            + list((scratch / "org").rglob("*.java"))
        )
        run([jdk_bin / "javac.exe", "--release", "8", "-classpath", PLATFORM, "-d", classes, *java_sources], env=env)
        class_files = sorted(classes.rglob("*.class"))
        run([BUILD_TOOLS / "d8.bat", "--release", "--lib", PLATFORM, "--min-api", "26", "--output", dex, *class_files], env=env)

        # 3. Stage DEX, native libs, and alignment assets into base.apk
        with zipfile.ZipFile(scratch / "base.apk", "a") as apk_zip:
            dex_files = sorted(dex.glob("classes*.dex"))
            for df in dex_files:
                apk_zip.write(df, df.name, compress_type=zipfile.ZIP_DEFLATED)
            discord_dex = PREBUILT / "discord-sdk.dex"
            if discord and not discord_dex.exists():
                print(f"WARNING: {discord_dex} not found; building without Discord Rich Presence", flush=True)
            discord = discord and discord_dex.exists()
            if discord:
                next_idx = len(dex_files) + 1
                apk_zip.write(discord_dex, f"classes{next_idx}.dex", compress_type=zipfile.ZIP_DEFLATED)

            for abi in abis:
                triple = abi_to_triple[abi]
                so = ROOT / "target" / triple / "android" / "libytm_rs.so"
                apk_zip.write(so, f"lib/{abi}/libytm_rs.so", compress_type=zipfile.ZIP_DEFLATED)

                # Copy libc++_shared.so + prebuilt alignment & Discord libs
                add_lib(apk_zip, LLVM / "sysroot/usr/lib" / triple / "libc++_shared.so", abi)

                for extra in ("libonnxruntime.so", "libytm_transcription.so"):
                    p = ROOT / "target/lyric-alignment/jni" / abi / extra
                    if p.exists():
                        add_lib(apk_zip, p, abi)

                if discord:
                    for extra in ("libdiscord_partner_sdk.so", "libytm_discord.so"):
                        p = PREBUILT / "lib" / abi / extra
                        if p.exists():
                            add_lib(apk_zip, p, abi)

            # The lyric models (~155 MB) are not bundled: the app downloads them on first
            # use over Wi-Fi (src/android/models.rs). Only their licence notices ship.
            notices = ROOT / "android/alignment/notices"
            for nf in sorted(notices.rglob("*")):
                if nf.is_file():
                    rel = nf.relative_to(notices).as_posix()
                    apk_zip.write(nf, f"assets/alignment/notices/{rel}", compress_type=zipfile.ZIP_DEFLATED)

        # 4. Align (16 KB page alignment for Android 15+) and sign
        aligned = scratch / "aligned.apk"
        run([BUILD_TOOLS / "zipalign.exe", "-P", "16", "-f", "4", scratch / "base.apk", aligned], env=env)
        run([
            BUILD_TOOLS / "apksigner.bat", "sign",
            "--ks", KEYSTORE,
            "--ks-key-alias", KEY_ALIAS,
            "--ks-pass", f"pass:{KEY_PASS}",
            "--key-pass", f"pass:{KEY_PASS}",
            "--out", out_apk,
            aligned,
        ], env=env)
        run([BUILD_TOOLS / "apksigner.bat", "verify", "--verbose", out_apk], env=env)
    print(f"\n=== BUILT APK: {out_apk} ({out_apk.stat().st_size:,} bytes) ===", flush=True)


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--abi", action="append", choices=["arm64-v8a", "x86_64"], help="ABIs to include")
    p.add_argument("--out", type=Path, default=ROOT / "target/ytm-rs-0.3.3-android.23.apk")
    p.add_argument("--skip-rust", action="store_true")
    p.add_argument("--no-discord", action="store_true", help="leave out Discord Rich Presence (saves ~7 MB per ABI)")
    args = p.parse_args()
    build(args.abi or ["arm64-v8a"], args.out, skip_rust=args.skip_rust, discord=not args.no_discord)
