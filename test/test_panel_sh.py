"""panel.sh must keep the code it runs as root where only root can replace it. Needs Linux and root."""
import os
import stat
import subprocess
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))

with tempfile.TemporaryDirectory() as tmp:
    fake = os.path.join(tmp, "app_process")
    with open(fake, "w") as f:
        f.write('#!/bin/sh\necho "$CLASSPATH" > "%s/classpath"\nsleep 3\n' % tmp)
    os.chmod(fake, 0o755)
    with open(os.path.join(HERE, "..", "panel.sh")) as f:
        script = f.read()
    script = script.replace("/system/bin/app_process", fake).replace("/data/", tmp + "/data/")
    os.makedirs(tmp + "/data/local/tmp")
    copy = os.path.join(tmp, "panel.sh")
    with open(copy, "w") as f:
        f.write(script)

    subprocess.run(["sh", copy], check=True, stdout=subprocess.DEVNULL)

    with open(tmp + "/classpath") as f:
        dex = f.read().strip()
    folder = os.path.dirname(dex)
    assert not folder.startswith(tmp + "/data/local/tmp"), "dex is in a folder the shell user owns: " + dex
    assert stat.S_IMODE(os.stat(folder).st_mode) == 0o700, "dex folder is not root only"
    assert stat.S_IMODE(os.stat(dex).st_mode) == 0o400, "dex is writable"
    assert os.path.isfile(folder + "/fpanel.log"), "log is not beside the dex"

print("OK: panel.sh keeps its code in a root-only folder")
