"""Updating an installed GBOS from a newer checkout of this repository.

    gbos-install.py update                 fetch, pull and apply (asks for sudo for the root parts)
    gbos-install.py update status [--json] what is new upstream and what updating would run, without changing anything
    gbos-install.py update pull            git pull --ff-only (as you, never root)
    gbos-install.py update plan [--json]   the steps for what changed since the last install or update
    gbos-install.py update apply           run those steps, then record this version as installed
    gbos-install.py update record          record this version as installed (the installer does this after Host services)

The work happens in the same steps a fresh install runs, so an update is a re-run of only the steps the changed files
feed: Prepare rebuilds what changed (it skips what is up to date), Host services reinstalls the scripts and restarts the
services, the GNOME extension is copied again, the root services are reinstalled, and on a full GBOS install the
overlay is baked again. Two things it never does by itself: Build and reset (it moves Android's data aside), and
anything on the phone that needs you there. Both are listed as things to do by hand.

The installed version is kept in ~/.config/gbos/installed.json. An install from before the updater has no record: its
first update runs every step that applies to the install type.
"""
import json
import os
import re
import shlex
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
CONF_DIR = os.path.join(os.environ.get("XDG_CONFIG_HOME") or os.path.expanduser("~/.config"), "gbos")
INSTALLER_CFG = os.path.join(CONF_DIR, "installer.json")       # the installer GUI's choices (work folder, mode, ...)
INSTALLED = os.path.join(CONF_DIR, "installed.json")
EXT_UUID = "gbos-phonehub@thewraith420"
SYSTEM_UNITS = {"lan": "gb-lan.service", "wifi": "gb-wifi-host.service", "bt": "gb-bt-bridge.service",
                "firewall": "gb-firewall.service"}


def say(msg=""):
    print(msg, flush=True)


def git(*args, check=True):
    r = subprocess.run(["git", "-C", ROOT] + list(args), capture_output=True, text=True)
    if check and r.returncode != 0:
        raise RuntimeError("git %s: %s" % (" ".join(args), (r.stderr or r.stdout).strip()))
    return r.stdout.strip()


def is_git():
    return os.path.isdir(os.path.join(ROOT, ".git"))


def config():
    """The installer's saved choices, with the same defaults as the GUI."""
    home = os.path.expanduser("~")
    cfg = {"downloads": os.path.join(home, "gbos", "dl"), "work": os.path.join(home, "gbos", "work"),
           "source": "prebuilt", "phone_hub": True, "bluetooth": False, "gnome_extension": True, "firewall": True,
           "mode": None}
    try:
        with open(INSTALLER_CFG) as f:
            cfg.update(json.load(f))
    except (OSError, ValueError):
        pass
    if cfg.get("mode") not in ("full", "gnome"):
        cfg["mode"] = "gnome" if integration_env() else "full"
    return cfg


def integration_env():
    env = os.path.join(CONF_DIR, "gbos.env")
    try:
        with open(env) as f:
            return any(l.strip() == "GB_INTEGRATION_ONLY=1" for l in f)
    except OSError:
        return False


def installed_commit():
    try:
        with open(INSTALLED) as f:
            return json.load(f).get("commit")
    except (OSError, ValueError):
        return None


def record(commit=None):
    commit = commit or git("rev-parse", "HEAD")
    os.makedirs(CONF_DIR, exist_ok=True)
    tmp = INSTALLED + ".tmp"
    with open(tmp, "w") as f:
        json.dump({"commit": commit, "version": version(), "time": time.strftime("%Y-%m-%dT%H:%M:%S%z")}, f, indent=2)
        f.write("\n")
    os.replace(tmp, INSTALLED)
    return commit


def version():
    try:
        with open(os.path.join(ROOT, "VERSION")) as f:
            return f.read().strip()
    except OSError:
        return "unknown"


def release_url():
    """Where the prebuilt binaries of this version are: the GitHub release of the repository this was cloned from."""
    try:
        url = git("remote", "get-url", "origin")
    except RuntimeError:
        return None
    m = re.match(r"(?:https://github\.com/|git@github\.com:)([^/]+/[^/]+?)(?:\.git)?$", url)
    return "https://github.com/%s/releases/download/v%s" % (m.group(1), version()) if m else None


def changed_files(base, head):
    """Files changed between base and head, or None when base is unknown (every step then applies)."""
    if not base:
        return None
    if subprocess.run(["git", "-C", ROOT, "merge-base", "--is-ancestor", base, head], capture_output=True).returncode:
        return None                 # history was rewritten or the record is from another clone
    out = git("diff", "--name-only", base, head)
    return [l for l in out.splitlines() if l]


def _read(path):
    try:
        with open(os.path.join(ROOT, path)) as f:
            return f.read()
    except OSError:
        return ""


def ext_installed():
    root = os.path.join(os.environ.get("XDG_DATA_HOME") or os.path.expanduser("~/.local/share"), "gnome-shell", "extensions")
    return os.path.isdir(os.path.join(root, EXT_UUID))


def system_parts():
    return [p for p, u in SYSTEM_UNITS.items() if os.path.exists(os.path.join("/etc/systemd/system", u))]


def phonehub_installed():
    return os.path.isdir(os.path.expanduser("~/.local/share/gbos/phonehub"))


def build_plan(base, head):
    """{"steps": [...], "manual": [...], "notes": [...]} for updating an install made from `base` to `head`."""
    cfg = config()
    gnome = cfg["mode"] == "gnome"
    W, D = cfg["work"], cfg["downloads"]
    files = changed_files(base, head)
    everything = files is None
    files = files or []

    def touched(*prefixes):
        return everything or any(f.startswith(prefixes) for f in files)

    bake_sh = _read("recipe/bake-apps.sh")
    image_sh = _read("recipe/try.sh") + _read("recipe/build-system-img.sh")

    def feeds(f, text):
        name = os.path.basename(f)
        if f.startswith("android/"):
            name = f.split("/")[1]
        return bool(name) and name in text

    steps, manual, notes = [], [], []
    me = [sys.executable, os.path.join(HERE, "gbos-install.py")]
    host = os.path.join(ROOT, "host", "install-host.sh")

    # 1. inputs and the work folder
    if touched("sources.lock"):
        steps.append({"id": "fetch", "title": "Download new pinned inputs",
                      "argv": me + ["fetch", "--downloads", D] + (["--gnome"] if gnome else [])})
    if not gnome and cfg["source"] == "prebuilt" and touched("prebuilt.sha256"):
        url = release_url()
        if url:
            steps.append({"id": "prebuilt", "title": "Download the new prebuilt binaries",
                          "argv": me + ["fetch-prebuilt", "--url", url, "--dest", os.path.join(D, "prebuilt")]})
        else:
            manual.append("The prebuilt binaries changed, and this clone has no GitHub origin to fetch them from: run "
                          "the Download step.")
    if touched("android/", "recipe/", "assets/", "sources.lock", "prebuilt.sha256", "installer/gbos-install.py"):
        argv = me + ["prepare", "--downloads", D, "--work", W]
        if gnome:
            argv.append("--gnome")
        else:
            argv += ["--prebuilt", os.path.join(D, "prebuilt")] if cfg["source"] == "prebuilt" else ["--ndk", "auto"]
            if cfg["phone_hub"]:
                argv.append("--phone-hub")
        steps.append({"id": "prepare", "title": "Prepare: rebuild what changed", "argv": argv})

    # 2. root services
    parts = system_parts()
    if parts and touched("host/system/", "host/install-host.sh"):
        if gnome:
            parts = [p for p in parts if p == "firewall"]
        if parts:
            steps.append({"id": "system", "title": "Reinstall the root services (%s)" % ", ".join(parts),
                          "argv": [host, "system"] + parts, "root": True})

    # 3. the overlay (full GBOS only)
    image_changed = []
    if not gnome:
        bake = everything or "recipe/bake-apps.sh" in files
        for f in files:
            if f in ("recipe/try.sh", "recipe/build-system-img.sh"):
                image_changed.append(f)         # these two build the image: the bake script only names them
            elif f.startswith(("recipe/", "android/", "assets/")):
                if feeds(f, bake_sh):
                    bake = True
                elif feeds(f, image_sh):
                    image_changed.append(f)
        if bake:
            steps.append({"id": "session_stop", "title": "Stop the GBOS session", "kind": "session_stop",
                          "argv": ["waydroid", "session", "stop"]})
            steps.append({"id": "bake", "title": "Bake the overlay", "root": True,
                          "argv": ["bash", "-c", 'waydroid container stop >/dev/null 2>&1 || true; cd "$1" && ./bake-apps.sh',
                                   "bake", W]})
    if image_changed:
        manual.append("These changes are only in the GBOS system image: %s. They take effect after Build and reset, "
                      "which moves Android's data aside (it is not deleted). Nothing is lost by waiting."
                      % ", ".join(sorted(set(image_changed))))

    # 4. the user services, the extension
    if (phonehub_installed() or gnome) and touched("host/phonehub/", "host/install-host.sh", "android/touch_injector/"):
        steps.append({"id": "phonehub", "title": "Reinstall the phone-link services",
                      "argv": [host, "integration" if gnome else "phonehub", "--work", W]})
    if ext_installed() and touched("host/gnome-extension/"):
        steps.append({"id": "extension", "title": "Reinstall the GNOME extension", "argv": [host, "gnome-extension"]})
        notes.append("The GNOME extension changed: log out and back in to load the new version (GNOME on Wayland "
                     "cannot reload an extension in place).")
    if any(s["id"] == "session_stop" for s in steps):
        steps.append({"id": "session_start", "title": "Start GBOS again", "kind": "session_start",
                      "argv": ["setsid", "-f", "waydroid", "session", "start"]})

    # 5. the phone
    if touched("android/gbcast_app/"):
        manual.append("GBOS Cast (the phone app) changed: run \"Set up your phone\" again, with Wireless debugging on, "
                      "to install the new version. Pairing and settings are kept.")
    if touched("android/touch_injector/"):
        notes.append("The phone helper changed: press Re-arm in GBOS Cast (or in the GNOME extension) once; Re-arm "
                     "notices the old helper and replaces it.")
    if touched("installer/"):
        notes.append("The installer itself changed: close and reopen the installer window to use the new version.")
    return {"steps": steps, "manual": manual, "notes": notes, "everything": everything, "files": len(files),
            "mode": cfg["mode"]}


def upstream():
    try:
        return git("rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}")
    except RuntimeError:
        return None


def status(as_json):
    if not is_git():
        res = {"schema": 1, "git": False, "message": "This copy was not cloned with git, so it cannot update itself: "
                                                      "download the new release and run its installer."}
        print(json.dumps(res) if as_json else res["message"])
        return 0
    head = git("rev-parse", "HEAD")
    up = upstream()
    fetched = True
    if up:
        r = subprocess.run(["git", "-C", ROOT, "fetch", "--quiet"], capture_output=True, text=True)
        fetched = r.returncode == 0
    target = git("rev-parse", up) if up else head
    behind = int(git("rev-list", "--count", "HEAD..%s" % target)) if up else 0
    subjects = git("log", "--format=%h %s", "HEAD..%s" % target).splitlines() if behind else []
    base = installed_commit()
    plan = build_plan(base, target)
    res = {"schema": 1, "git": True, "branch": git("rev-parse", "--abbrev-ref", "HEAD"), "upstream": up,
           "fetched": fetched, "head": head, "target": target, "installed": base, "behind": behind,
           "commits": subjects, "plan": plan,
           "pending": bool(plan["steps"] or plan["manual"]) if (behind or base != head) else False}
    if as_json:
        print(json.dumps(res))
        return 0
    if not fetched:
        say("(could not reach the remote: showing what is known locally)")
    if behind:
        say("%d new change(s) on %s:" % (behind, up))
        for s in subjects[:30]:
            say("  " + s)
    else:
        say("This copy is up to date with %s." % (up or "its branch"))
    if not res["pending"]:
        say("The installed GBOS matches this copy: nothing to do.")
        return 0
    show_plan(plan, base)
    return 0


def show_plan(plan, base):
    if plan["everything"]:
        say("No record of the installed version%s: every step for a %s install applies."
            % ("" if base else " (installed before the updater existed)",
               "GNOME Integration" if plan["mode"] == "gnome" else "full GBOS"))
    if plan["steps"]:
        say("Updating runs:")
        for s in plan["steps"]:
            say("  - %s%s" % (s["title"], "  (as root)" if s.get("root") else ""))
    for m in plan["manual"]:
        say("To do by hand: " + m)
    for n in plan["notes"]:
        say("Note: " + n)


def pull():
    if os.geteuid() == 0:
        say("Run the update as your normal user, not with sudo: git run as root leaves files in this copy that your "
            "user can no longer change.")
        return 1
    if not is_git():
        say("This copy was not cloned with git: download the new release instead.")
        return 1
    if not upstream():
        say("This branch has no upstream to pull from.")
        return 1
    r = subprocess.run(["git", "-C", ROOT, "pull", "--ff-only"], text=True)
    if r.returncode:
        say("git pull failed (see above). Local changes to tracked files, or a branch that went its own way, stop an "
            "update: commit or stash them, then try again.")
    return r.returncode


def run_step(s):
    argv = s["argv"]
    if s.get("root") and os.geteuid() != 0:
        argv = ["sudo"] + argv          # sudo sets SUDO_USER, which the recipe scripts use to find you
    say("$ " + " ".join(shlex.quote(a) for a in argv))
    return subprocess.run(argv).returncode


def apply():
    if os.geteuid() == 0:
        say("Run the update as your normal user; it asks for sudo for the parts that need root.")
        return 1
    head = git("rev-parse", "HEAD")
    base = installed_commit()
    if base == head:
        say("The installed GBOS already matches this copy: nothing to do.")
        return 0
    plan = build_plan(base, head)
    show_plan(plan, base)
    for s in plan["steps"]:
        say("")
        say("== " + s["title"])
        rc = run_step(s)
        if rc and s.get("kind") != "session_stop":
            say("failed (exit status %d): the update stopped here. Fix the cause and run it again; finished steps "
                "are quick the second time." % rc)
            return rc
    record(head)
    say("")
    say("Updated to %s (%s)." % (head[:12], version()))
    for m in plan["manual"]:
        say("To do by hand: " + m)
    for n in plan["notes"]:
        say("Note: " + n)
    return 0


def main(argv):
    action = argv[0] if argv else "all"
    as_json = "--json" in argv
    try:
        if action == "status":
            return status(as_json)
        if action == "pull":
            return pull()
        if action == "plan":
            plan = build_plan(installed_commit(), git("rev-parse", "HEAD"))
            if as_json:
                print(json.dumps(plan))
            else:
                show_plan(plan, installed_commit())
            return 0
        if action == "apply":
            return apply()
        if action == "record":
            say("recorded %s as installed" % record()[:12])
            return 0
        if action == "all":
            rc = pull()
            if rc:
                return rc
            # the pull may have brought a new updater: let the new code plan and apply
            os.execv(sys.executable, [sys.executable, os.path.join(HERE, "gbos-install.py"), "update", "apply"])
        say("unknown update action %r (status, pull, plan, apply, record)" % action)
        return 2
    except RuntimeError as e:
        say(str(e))
        return 1
