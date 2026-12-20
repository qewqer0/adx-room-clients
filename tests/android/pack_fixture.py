"""Make a standalone emulator test from a public ADX build. Does not install or sign the game."""
import argparse
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile
import zipfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("work", "jdk", "tools", "platform", "output"):
        parser.add_argument("--" + name, type=lambda p: Path(p).resolve(), required=True)
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    jar = args.work / "addon.jar"
    jdk = args.jdk / "bin"
    tools = args.tools
    with zipfile.ZipFile(args.work / "ADX-LAN.apk") as game:
        addon = game.read("classes2.dex")
    with tempfile.TemporaryDirectory(prefix="import-qa-") as temp:
        base = Path(temp)
        env = dict(os.environ, ADX_TEST_PASS=secrets.token_hex(18))

        def run(*command):
            subprocess.run(command, cwd=base, env=env, check=True)

        shutil.copyfile(here / "AndroidManifest.xml", base / "AndroidManifest.xml")
        run(tools / "aapt.exe", "package", "-M", "AndroidManifest.xml", "-I", args.platform,
            "-F", "fixture.apk")
        run(jdk / "javac.exe", "-encoding", "UTF-8", "--release", "11", "-classpath",
            os.pathsep.join(map(str, (args.platform, jar))), "-d", "classes", here / "OfficialImportRegression.java")
        run(jdk / "jar.exe", "cf", "tests.jar", "-C", "classes", "io")
        run(jdk / "java.exe", "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8", "--min-api", "26",
            "--lib", args.platform, "--classpath", jar, "--output", ".", "tests.jar")
        with zipfile.ZipFile(base / "fixture.apk", "a") as apk:
            apk.write(base / "classes.dex", "classes.dex")
            apk.writestr("classes2.dex", addon)
        run(jdk / "keytool.exe", "-genkeypair", "-keystore", "test.p12", "-alias", "qa",
            "-storepass:env", "ADX_TEST_PASS", "-keypass:env", "ADX_TEST_PASS",
            "-keyalg", "RSA", "-dname", "CN=Local ADX import test", "-validity", "7")
        signer = (jdk / "java.exe", "-jar", tools / "lib/apksigner.jar")
        run(*signer, "sign", "--ks", "test.p12", "--ks-pass", "env:ADX_TEST_PASS",
            "--out", "signed.apk", "fixture.apk")
        run(*signer, "verify", "signed.apk")
        with zipfile.ZipFile(base / "signed.apk") as apk:
            if apk.read("classes2.dex") != addon:
                raise ValueError("Test did not preserve the original add-on DEX")
        with (base / "signed.apk").open("rb") as source, args.output.open("xb") as output:
            shutil.copyfileobj(source, output)
    print(args.output)


if __name__ == "__main__":
    main()
