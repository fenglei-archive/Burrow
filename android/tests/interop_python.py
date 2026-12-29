"""Java(Android 协议实现) <-> Python 原型 的真实会话互通测试。"""

import json
import os
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, "/root/workspace/securechat")
from securechat.identity import Identity, PreKeyStore
from securechat.session import accept_init

ANDROID = "/root/workspace/android"
CP = ":".join([
    f"{ANDROID}/build/test-classes",
    f"{ANDROID}/sdk-dl/bcprov-jdk18on-1.78.1.jar",
    f"{ANDROID}/sdk-dl/json-20240303.jar",
])


def wait_for(path, timeout=30.0):
    end = time.time() + timeout
    while not os.path.exists(path):
        if time.time() > end:
            raise AssertionError(f"timeout waiting for {path}")
        time.sleep(0.05)


def main():
    d = tempfile.mkdtemp(prefix="sc-interop-")
    bob = Identity.generate()
    store = PreKeyStore(bob)
    with open(os.path.join(d, "bundle.json"), "w") as f:
        json.dump(store.bundle(), f)

    java = subprocess.Popen(
        ["java", "-cp", CP, "org.securechat.mobile.crypto.InteropPeer", d],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    try:
        wait_for(os.path.join(d, "init.json"))
        init = json.load(open(os.path.join(d, "init.json")))
        session, first = accept_init(store, init)
        assert first == b"hello from java", first
        with open(os.path.join(d, "safety_python.txt"), "w") as f:
            f.write(session.safety_number)
        with open(os.path.join(d, "reply.json"), "w") as f:
            json.dump(session.encrypt("reply from python"), f)

        wait_for(os.path.join(d, "msg2.json"))
        msg2 = json.load(open(os.path.join(d, "msg2.json")))
        assert session.decrypt(msg2) == "second from java"
        with open(os.path.join(d, "final.json"), "w") as f:
            json.dump(session.encrypt("final from python"), f)

        out, _ = java.communicate(timeout=30)
        assert java.returncode == 0, out
        assert open(os.path.join(d, "decrypted_reply.txt")).read() == "reply from python"
        assert open(os.path.join(d, "final_plain.txt")).read() == "final from python"
        js = open(os.path.join(d, "safety_java.txt")).read()
        ps = open(os.path.join(d, "safety_python.txt")).read()
        assert js == ps, (js, ps)
        print("JAVA <-> PYTHON INTEROP OK;", out.strip())
    finally:
        if java.poll() is None:
            java.kill()


if __name__ == "__main__":
    main()
