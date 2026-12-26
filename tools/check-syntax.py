#!/usr/bin/env python3
"""Syntax check of every tracked shell, Python, JavaScript, XML and JSON file; nothing is run.
Needs git, bash and node. Exit status 0 = all fine."""
import json
import os
import subprocess
import sys
import tempfile
import warnings
import xml.dom.minidom

os.chdir(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
warnings.simplefilter("error", SyntaxWarning)       # e.g. "\d" in a plain string: an error in a later Python
counts, bad = {}, 0


def run(*cmd):
    r = subprocess.run(cmd, capture_output=True, text=True)
    return "" if r.returncode == 0 else (r.stderr or r.stdout).strip() or "exit status %d" % r.returncode


def shell(path, first):
    # Android's scripts name /system/bin/sh (mksh), which this PC does not have; bash accepts what they use.
    return run("sh" if first.split()[:1] in (["#!/bin/sh"], ["#!/usr/bin/sh"]) else "bash", "-n", path)


def python(path, _first):
    with open(path, "rb") as f:
        compile(f.read(), path, "exec", dont_inherit=True)


def javascript(path, _first):
    with open(path, encoding="utf-8") as f:
        text = f.read()
    # The GNOME extension's files are modules, frida's are plain scripts; node tells them apart by the file name.
    module = any(ln.startswith(("import ", "export ")) for ln in text.splitlines())
    with tempfile.TemporaryDirectory() as d:
        copy = os.path.join(d, os.path.basename(path)[:-3] + (".mjs" if module else ".cjs"))
        with open(copy, "w", encoding="utf-8") as f:
            f.write(text)
        return run("node", "--check", copy)


def xml_file(path, _first):
    xml.dom.minidom.parse(path).unlink()


def json_file(path, _first):
    with open(path, encoding="utf-8") as f:
        json.load(f)


KINDS = {".sh": shell, ".py": python, ".js": javascript, ".xml": xml_file, ".svg": xml_file, ".json": json_file}

for path in subprocess.run(["git", "ls-files", "-z"], check=True, capture_output=True, text=True).stdout.split("\0"):
    if not os.path.isfile(path) or os.path.islink(path):
        continue
    with open(path, "rb") as f:
        first = f.readline(200).decode("utf-8", "replace")
    check = KINDS.get(os.path.splitext(path)[1])
    if check is None and first.startswith("#!"):
        check = python if "python" in first else shell if first.split("/")[-1].split()[-1].endswith("sh") else None
    if check is None:
        continue
    try:
        problem = check(path, first)
    except Exception as e:
        problem = "%s: %s" % (type(e).__name__, e)
    counts[check.__name__] = counts.get(check.__name__, 0) + 1
    if problem:
        bad += 1
        print("FAIL  %s\n%s" % (path, problem))

print(", ".join("%s: %d" % kv for kv in sorted(counts.items())))
print("FAILED: %d" % bad if bad else "all passed")
sys.exit(bad != 0)
