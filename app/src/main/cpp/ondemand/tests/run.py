#!/usr/bin/env python3
"""Runs the preload library on Linux against a fake app: python3 run.py"""
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time

here = os.path.dirname(os.path.abspath(__file__))
tmp = tempfile.mkdtemp()
lib = os.path.join(tmp, "ondemand.so")
subprocess.check_call(["cc", "-std=gnu11", "-O2", "-fPIC", "-shared", "-fvisibility=hidden", "-U_FORTIFY_SOURCE",
                       "-D_FORTIFY_SOURCE=0", "-Wall", "-Wextra", "-Werror", "-o", lib,
                       os.path.join(here, "..", "ondemand_hooks.c"), "-ldl"])
SIZE = 300_000
DATA = bytes(range(1, 251)) * (SIZE // 250)
name = f"ondemand-test-{os.getpid()}"
asked = []


def answer(conn):
    path = conn.makefile("rb").readline().rstrip(b"\n").decode()
    asked.append(os.path.basename(path))
    if "missing" in path:
        conn.sendall(b"0")
    else:
        time.sleep(0.3)
        with open(path, "r+b") as f:
            f.write(DATA)
        os.chmod(path, 0o600)
        conn.sendall(b"1")
    conn.close()


def serve(server):
    while True:
        conn, _ = server.accept()
        threading.Thread(target=answer, args=(conn,), daemon=True).start()


server = socket.socket(socket.AF_UNIX)
server.bind("\0" + name)
server.listen(16)
threading.Thread(target=serve, args=(server,), daemon=True).start()


def placeholder(label):
    path = os.path.join(tmp, label)
    with open(path, "wb") as f:
        f.truncate(SIZE)
    os.chmod(path, 0o1600)
    return path


def run(code, path, env=None):
    base = dict(os.environ, LD_PRELOAD=lib, GN_ONDEMAND_SOCKET=name)
    base.update(env or {})
    head = "import os,sys,mmap;p=sys.argv[1];f=os.open(p,os.O_RDONLY);S=os.fstat(f).st_size\n"
    return subprocess.run([sys.executable, "-c", head + code, path], env=base, capture_output=True, text=True)


check = "import hashlib;print(hashlib.sha1(b).hexdigest())"
import hashlib  # noqa: E402
want = hashlib.sha1(DATA).hexdigest()
cases = {
    "read": "b=b''\nwhile len(b)<S: b+=os.read(f,S)\n",
    "pread": "b=os.pread(f,S,0)\n",
    "preadv": "a=bytearray(S);os.preadv(f,[a],0);b=bytes(a)\n",
    "readv": "a=bytearray(S);os.readv(f,[a]);b=bytes(a)\n",
    "mmap": "b=mmap.mmap(f,S,prot=mmap.PROT_READ)[:]\n",
    "threads": "import threading\nr=[]\nt=[threading.Thread(target=lambda:r.append(os.pread(f,S,0))) for _ in range(8)]\n"
               "[x.start() for x in t];[x.join() for x in t]\nassert len(set(r))==1;b=r[0]\n",
}
for label, code in cases.items():
    out = run(code + check, placeholder(label))
    assert out.stdout.strip() == want, (label, out)
    assert label in asked, label
    print("ok", label)

count = len(asked)
out = run("b=os.pread(f,S,0)\n" + check, os.path.join(tmp, "read"))
assert out.stdout.strip() == want and len(asked) == count
print("ok complete file is not asked for")

out = run("try: os.pread(f,S,0)\nexcept OSError as e: print(e.errno)", placeholder("missing"))
assert out.stdout.strip() == "5", out
print("ok failed download is EIO, never zeros")

out = run("print(os.pread(f,4,0))", placeholder("off"), {"GN_ONDEMAND_SOCKET": ""})
assert "\\x00\\x00" in out.stdout and "off" not in asked
print("ok disabled without the variable")
