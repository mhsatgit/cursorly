"""Install and exercise the release from an elevated shell on a clean Windows PC."""

import argparse
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
from tempfile import mkdtemp
import time
import tomllib
from urllib.error import URLError
from urllib.request import ProxyHandler, build_opener
import winreg

from websockets.sync.client import connect


UNINSTALL_KEY = r"Software\Microsoft\Windows\CurrentVersion\Uninstall\Cursorly.WindowsHost_is1"
SILENT_FLAGS = ["/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART"]
REPO = Path(__file__).resolve().parents[2]


def installed_version(install_dir):
    with winreg.OpenKey(
        winreg.HKEY_LOCAL_MACHINE, UNINSTALL_KEY, access=winreg.KEY_READ | winreg.KEY_WOW64_64KEY
    ) as key:
        location = winreg.QueryValueEx(key, "InstallLocation")[0]
        if Path(location).resolve() != install_dir:
            raise RuntimeError(f"Cursorly is already installed at {location}. Use a clean Windows PC for this test.")
        return winreg.QueryValueEx(key, "DisplayVersion")[0]


def stop_host(pid):
    # Attach from a separate process so Ctrl+C only reaches the host's private console.
    send_ctrl_c = """
import ctypes
import sys

console = ctypes.WinDLL('kernel32', use_last_error=True)
console.FreeConsole()
if not console.AttachConsole(int(sys.argv[1])):
    raise ctypes.WinError(ctypes.get_last_error())
if not console.SetConsoleCtrlHandler(None, True):
    raise ctypes.WinError(ctypes.get_last_error())
if not console.GenerateConsoleCtrlEvent(0, 0):
    raise ctypes.WinError(ctypes.get_last_error())
"""
    result = subprocess.run(
        [sys.executable, "-I", "-c", send_ctrl_c, str(pid)], timeout=5,
        creationflags=subprocess.CREATE_NO_WINDOW, capture_output=True, text=True,
    )
    if result.returncode:
        raise RuntimeError(f"Could not send Ctrl+C to the host console: {result.stderr.strip()}")


def check_host(app, work, env):
    cli = subprocess.run(
        [str(app), "--help"], env=env, cwd=work, check=True, capture_output=True, timeout=15
    )
    assert b"--mode" in cli.stdout and b"--port" in cli.stdout

    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]

    log_path = work / "host.log"
    startup = subprocess.STARTUPINFO()
    startup.dwFlags = subprocess.STARTF_USESHOWWINDOW
    startup.wShowWindow = subprocess.SW_HIDE
    with log_path.open("wb") as log:
        host = subprocess.Popen(
            [str(app), "--port", str(port)], cwd=work, env=env,
            stdout=log, stderr=subprocess.STDOUT, startupinfo=startup,
            creationflags=subprocess.CREATE_NEW_CONSOLE,
        )
        try:
            url = f"http://127.0.0.1:{port}"
            http = build_opener(ProxyHandler({}))
            deadline = time.monotonic() + 15
            while True:
                try:
                    with http.open(f"{url}/api/info", timeout=2) as response:
                        info = json.load(response)
                    break
                except (URLError, TimeoutError):
                    if host.poll() is not None or time.monotonic() >= deadline:
                        raise RuntimeError(f"The installed host failed to start. See {log_path}.")
                    time.sleep(0.2)
            assert info["service"] == "cursorly" and info["ws_port"] == port
            with http.open(url, timeout=3) as response:
                assert b"<title>Cursorly Trackpad</title>" in response.read()

            with connect(f"ws://127.0.0.1:{port}/ws", proxy=None, open_timeout=5, close_timeout=2) as ws:
                assert json.loads(ws.recv(timeout=3))["event"] == "state_sync"
                ws.send(json.dumps({"action": "ping", "t": 1}))
                assert json.loads(ws.recv(timeout=3)) == {"event": "pong", "t": 1}

            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
                udp.settimeout(3)
                udp.sendto(b"CURSORLY_DISCOVER_V1", ("127.0.0.1", 41234))
                payload, _ = udp.recvfrom(8192)
                info = json.loads(payload)
                assert info["service"] == "cursorly" and info["ws_port"] == port
                bluetooth = "available" if info.get("bt_channel") else "unavailable"
                print(f"Bluetooth RFCOMM listener from discovery: {bluetooth}.", flush=True)

            stop_host(host.pid)
            assert host.wait(timeout=10) == 0
        finally:
            if host.poll() is None:
                host.terminate()
            host.wait(timeout=10)
    assert b"Cursorly stopped cleanly." in log_path.read_bytes()
    print("Installed CLI, host startup, browser trackpad, API, WebSocket, UDP discovery, and Ctrl+C passed.", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("installer", type=Path)
    parser.add_argument("--previous", type=Path, help="Optional older machine-wide installer for an upgrade test.")
    parser.add_argument("--default-directory", action="store_true", help="Test setup's default Program Files destination.")
    args = parser.parse_args()
    installer = args.installer.resolve(strict=True)
    assert installer.stat().st_size <= 50_000_000
    with (REPO / "pyproject.toml").open("rb") as project:
        expected = tomllib.load(project)["project"]["version"]

    test_dir = REPO / "build" / "windows"
    test_dir.mkdir(parents=True, exist_ok=True)
    work = Path(mkdtemp(prefix="setup-smoke-", dir=test_dir))
    if args.default_directory:
        install_dir = (Path(os.environ["ProgramFiles"]) / "Cursorly").resolve()
        directory_args = []
    else:
        install_dir = work / "Custom Parent" / "Installed Cursorly"
        directory_args = [f"/DIR={install_dir}"]
    if install_dir.exists():
        raise RuntimeError(f"The test destination already exists at {install_dir}.")
    try:
        installed_version(install_dir)
    except FileNotFoundError:
        pass
    else:
        raise RuntimeError("Cursorly is already registered. Use a clean Windows PC for this test.")

    env = {key: value for key, value in os.environ.items() if not key.upper().startswith("PYTHON")}
    windows = Path(os.environ["SystemRoot"])
    env["PATH"] = os.pathsep.join((str(windows / "System32"), str(windows)))
    shortcut = Path(os.environ["ProgramData"]) / "Microsoft/Windows/Start Menu/Programs/Cursorly/Cursorly.lnk"
    if shortcut.exists():
        raise RuntimeError(f"The test's Start menu shortcut already exists at {shortcut}.")
    app = install_dir / "Cursorly.exe"
    uninstaller = install_dir / "unins000.exe"
    print(f"Setup test logs: {work}", flush=True)

    def install(setup, log):
        subprocess.run(
            [str(setup), "/SP-", *SILENT_FLAGS, *directory_args, f"/LOG={work / log}"],
            cwd=work, env=env, check=True, timeout=120,
        )

    try:
        install(args.previous.resolve(strict=True) if args.previous else installer, "install.log")
        initial_version = installed_version(install_dir)
        if args.previous:
            assert initial_version != expected
        else:
            assert initial_version == expected
        assert app.is_file() and shortcut.is_file() and uninstaller.is_file()
        install(installer, "upgrade.log")
        assert installed_version(install_dir) == expected
        assert shortcut.is_file() and uninstaller.is_file()
        check_host(app, work, env)
    finally:
        if uninstaller.is_file():
            subprocess.run(
                [str(uninstaller), *SILENT_FLAGS, f"/LOG={work / 'uninstall.log'}"],
                cwd=work, env=env, check=True, timeout=90,
            )
    # Inno's uninstaller finishes deleting its own files from a temporary process.
    deadline = time.monotonic() + 15
    while install_dir.exists() or shortcut.exists():
        if time.monotonic() >= deadline:
            raise RuntimeError(f"Uninstall left files behind. See {work / 'uninstall.log'}.")
        time.sleep(0.2)
    try:
        installed_version(install_dir)
    except FileNotFoundError:
        pass
    else:
        raise RuntimeError("Uninstall left the Cursorly registry entry behind.")
    operation = "upgrade" if args.previous else "reinstall"
    print(f"Install to {install_dir}, {operation}, Start menu shortcut, and uninstall passed.")


if __name__ == "__main__":
    main()
