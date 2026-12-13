#!/usr/bin/env python3
"""Run FM Plus Ultra's local and SMB simulations on an explicitly selected Android device.

From the repo root: python3 scripts/test_local_smb.py SERIAL
Requires a debug-enabled, unlocked Android 10+ device, JDK 21, SDK, Docker and FFmpeg.
Installs the debug and test APKs in place. Creates an isolated loopback Samba container
and pauses it during the read-timeout case. Uses generated files only. The test APK
includes a separate-UID player. Supply --player PACKAGE/ACTIVITY to exercise an installed
player that publishes an Android media session and reports or displays the video title. --storage-only skips foreground playback.
"""
import argparse
import os
import secrets
import subprocess
import tempfile
import uuid
from contextlib import ExitStack
from pathlib import Path

PACKAGE = "com.froslabs.filemanagerplusultra.debug"
ROOT = Path(__file__).resolve().parents[1]


def run(*args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def output(*args):
    return subprocess.check_output(args, text=True).strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial")
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--player")
    modes.add_argument("--storage-only", action="store_true")
    args = parser.parse_args()
    adb = ["adb", "-s", args.serial]
    if output(*adb, "get-state") != "device":
        parser.error("Selected device must be connected")
    os.chdir(ROOT)
    run("./gradlew", "assembleDebug", "assembleDebugAndroidTest", "--console=plain")
    run(*adb, "install", "-r", "app/build/outputs/apk/debug/app-debug.apk")
    run(*adb, "install", "-r", "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk")
    fixture_id = str(uuid.uuid4())
    image = "fmpu-simulation:" + fixture_id
    device_dir = "cache/fmpu-suite-" + fixture_id
    private = [*adb, "shell", "run-as", PACKAGE]
    with tempfile.TemporaryDirectory() as directory, ExitStack() as cleanup:
        work = Path(directory)
        (work / "Dockerfile").write_text(
            "FROM alpine:3.22\n"
            "RUN apk add --no-cache samba-server samba-common-tools && adduser -D probe "
            "&& mkdir /fixtures && chown probe /fixtures\n"
            "COPY smb.conf /etc/samba/smb.conf\n"
        )
        (work / "smb.conf").write_text(
            "[global]\nserver role = standalone server\nserver min protocol = SMB2\n"
            "map to guest = Never\n[fixtures]\npath = /fixtures\nread only = no\nvalid users = probe\n"
        )
        run("docker", "build", "-q", "-t", image, directory)
        cleanup.callback(subprocess.run, ["docker", "image", "rm", image], stdout=subprocess.DEVNULL)
        password = secrets.token_hex(20)
        container = subprocess.check_output([
            "docker", "run", "-d", "--rm", "--tmpfs", "/fixtures:size=12m,mode=1777", "-p", "127.0.0.1::445", "-e", "TEST_PASSWORD", image,
            "sh", "-ec", 'printf "%s\\n%s\\n" "$TEST_PASSWORD" "$TEST_PASSWORD" | smbpasswd -s -a probe >/dev/null; '
                         'unset TEST_PASSWORD; exec smbd --foreground --no-process-group'
        ], env={**os.environ, "TEST_PASSWORD": password}, text=True).strip()
        cleanup.callback(subprocess.run, ["docker", "rm", "-f", container], stdout=subprocess.DEVNULL)
        port = output("docker", "port", container, "445/tcp").rsplit(":", 1)[1]
        tunnel = output(*adb, "reverse", "tcp:0", "tcp:" + port)
        cleanup.callback(subprocess.run, [*adb, "reverse", "--remove", "tcp:" + tunnel])
        second_tunnel = output(*adb, "reverse", "tcp:0", "tcp:" + port)
        cleanup.callback(subprocess.run, [*adb, "reverse", "--remove", "tcp:" + second_tunnel])
        run(*private, "mkdir", device_dir)
        cleanup.callback(subprocess.run, [*private, "rm", "-r", device_dir])
        clip = work / "sample.mp4"
        run("ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
            "testsrc2=size=320x180:rate=24", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100",
            "-t", "5", "-c:v", "libx264", "-g", "24", "-c:a", "aac", "-movflags", "+faststart",
            "-metadata", "title=Fixture embedded title", "-metadata", "artist=FM test artist", str(clip))
        for name, data in [("sample.mp4", clip.read_bytes()), ("password", password.encode())]:
            run(*adb, "shell", "-T", "run-as", PACKAGE, "tee", f"{device_dir}/{name}",
                input=data, stdout=subprocess.DEVNULL)
        flags = ["-e", "fixtures", fixture_id, "-e", "disconnect", "true", "-e", "diskFull", "true", "-e", "secondPort", second_tunnel]
        if args.player:
            flags += ["-e", "player", args.player]
        if args.storage_only:
            flags += ["-e", "storageOnly", "true"]
        cmd = [*adb, "shell", "am", "instrument", "-w", "-e", "suite", "local-smb",
               "-e", "port", tunnel, *flags, PACKAGE + ".test/me.zhanghai.android.files.PlayTimeoutInstrumentation"]
        passed = False
        with subprocess.Popen(cmd, stdout=subprocess.PIPE, text=True) as process:
            try:
                for line in process.stdout:
                    print(line, end="", flush=True)
                    if "READY pause disposable Samba" in line:
                        run("docker", "pause", container, stdout=subprocess.DEVNULL)
                        run(*private, "touch", device_dir + "/paused")
                    if "READY resume disposable Samba" in line:
                        run("docker", "unpause", container, stdout=subprocess.DEVNULL)
                        run(*private, "touch", device_dir + "/resumed")
                    passed |= "PASS local and SMB simulation" in line
            finally:
                if process.poll() is None and not passed:
                    process.terminate()
        if not passed or process.returncode:
            raise SystemExit("Local/SMB simulation did not pass")


if __name__ == "__main__":
    main()
