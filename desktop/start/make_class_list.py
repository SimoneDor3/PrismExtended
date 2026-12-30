"""The classes Prism for Windows uses, for its quicker start (desktop.app.StartArchive): writes
desktop/src/main/resources/start/classes.lst.

    gradlew.bat -p desktop :createDistributable
    python desktop/start/make_class_list.py [the app's folder]      (about a minute; opens Prism's window, silent)

Run it before a release, once the code is final, then build the installer again. It isn't part of the build because it has
to open a window and go around Prism's pages, playing. An old list is never wrong, only a little slower: Java passes over
classes that are gone, and reads the ones the list doesn't know as it always did.

It runs a packaged Prism with a data folder of its own in %TEMP% (never the real one), signed out, at volume 0, and sends
it from page to page with prism:// links. No mouse or keyboard input. Only class names are written, nothing of this computer.
"""
import os, re, shutil, subprocess, sys, tempfile, time

HERE = os.path.dirname(os.path.abspath(__file__))
APP = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "../build/compose/binaries/main/app/Prism"))
OUT = os.path.join(HERE, "../src/main/resources/start/classes.lst")
EXE = os.path.join(APP, "Prism.exe")
PAGES = ["player", "home", "explore", "library", "liked", "search?q=beatles", "replay", "podcasts", "settings/looks", "settings/player", "player"]
# Java 17 gives up the whole archive at a line of 4,096 letters.
LONGEST = 4_095


def main():
    work = tempfile.mkdtemp(prefix="prism-classes-")
    raw = os.path.join(work, "raw.lst")
    env = dict(os.environ, _JAVA_OPTIONS=" ".join([
        "-Xshare:off", f"-Dprism.data={work}\\data", "-Dprism.volume=0", "-Dprism.updates=false", "-Dprism.autoplay=beatles"]))
    first = dict(env, _JAVA_OPTIONS=env["_JAVA_OPTIONS"] + f" -XX:DumpLoadedClassList={raw}")
    app = subprocess.Popen([EXE], env=first, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        time.sleep(15)
        for page in PAGES:
            subprocess.run([EXE, f"prism://{page}"], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30)
            time.sleep(3)
    finally:
        subprocess.run(["taskkill", "/F", "/T", "/PID", str(app.pid)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(1)
    kept, seen = [], set()
    for line in open(raw, encoding="utf-8", errors="replace"):
        line = line.rstrip()
        # Classes a page of code makes up as it runs ($Proxy12), and ones from outside the app, aren't there next time.
        if not line or line.startswith("#") or line in seen or len(line) > LONGEST or "source:" in line or re.search(r"\$Proxy\d", line):
            continue
        seen.add(line)
        kept.append(line)
    if len(kept) < 8_000:
        sys.exit(f"only {len(kept)} lines: Prism didn't come up properly; the list is left as it was")
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(kept) + "\n")
    print(f"{len(kept)} lines -> {os.path.normpath(OUT)}")
    shutil.rmtree(work, ignore_errors=True)


main()
