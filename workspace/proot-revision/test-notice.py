"""Exercise the revision launcher's exact JSON classifier with synthetic, offline data."""
import ctypes
import json
import os
from pathlib import Path
import subprocess
import tempfile
from uuid import uuid4

assert __debug__
here = Path(__file__).resolve().parent
body = ("[Notice] All your subagents and background tasks have been stopped due to server restart. "
        "If you want a subagent to continue working, it needs to be revived by sending it a new message. "
        "If resuming work, please check on status and restart as needed.")


def trial(lib, root):
    session = root.name
    inbox = root / "inbox"
    receipts = root / "notices"
    markers = inbox / "undelivered"
    for folder in (root, inbox, receipts, markers):
        folder.mkdir(mode=0o700)
    target = f"/root/.gemini/antigravity-cli/brain/{session}/.system_generated/messages".encode()
    bind = lib.agy_revision_bind
    bind.argtypes = [ctypes.c_char_p, ctypes.c_char_p]
    route = lib.agy_revision_route
    route.argtypes = [ctypes.c_char_p]
    source = os.fsencode(inbox)
    os.environ.pop("RIKKIHUB_AGY_REVISION", None)
    assert bind(source, target) < 0
    os.environ["RIKKIHUB_AGY_REVISION"] = str(root)
    assert bind(source, target + b"/extra") < 0
    assert bind(source + b"/other", target) < 0
    assert bind(b"/other", b"/workspace") == 0
    assert bind(source, target) == 1 and bind(source, target) < 0
    original = dict(recipient=session, sender="system", hideFromUser=True, content=body, priority="MESSAGE_PRIORITY_LOW")
    negatives = [
        dict(sender="user"), dict(content=body + " More"), dict(content=body + "\0More"),
        dict(hideFromUser=False), dict(hideFromUser=1), dict(hideFromUser="true"),
        dict(id=str(uuid4())), dict(recipient=str(uuid4())), dict(priority="MESSAGE_PRIORITY_HIGH"),
        dict(stepPayload={}), dict(sourceMetadata={"tool": {"id": str(uuid4())}}),
        dict(sender=session+"/task-17", content="Task complete"), dict(content="z"*4097),
    ]
    for n, change in enumerate(negatives + [{}]):
        ident = str(uuid4())
        path = markers / ident
        name = ident + ".json"
        data = json.dumps(dict(original, id=ident) | change).encode()
        (inbox / name).write_bytes(data)
        encoded = ctypes.create_string_buffer(os.fsencode(path), 4096)
        assert route(encoded) == 0
        if change:
            assert encoded.value == os.fsencode(path) and (inbox / name).read_bytes() == data, n
            assert not (receipts / name).exists(), n
        else:
            assert encoded.value == os.fsencode(receipts / ident)
            assert (receipts / name).read_bytes() == data and not (inbox / name).exists()
    assert len(list(receipts.iterdir())) == 1
    print("Revision inbox: 1 host notice, 13 unchanged controls, exact bind required.")


with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    prefix = os.getenv("JSON_C")
    deps = ["-I" + prefix + "/include", prefix + "/lib/libjson-c.a", "-lm"] if prefix else ["-ljson-c"]
    so = work / "notice.so"
    subprocess.run(["cc", "-D_GNU_SOURCE", "-fPIC", "-shared", "-Wall", "-Wextra", "-Werror",
                    "-o", str(so), str(here / "agy-revision.c"), *deps], check=True)
    trial(ctypes.CDLL(str(so)), work / str(uuid4()))
