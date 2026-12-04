"""Settles merge conflicts in strings.xml files the way the fork always has (D-024).

Merging an upstream release into the fork's main, both sides usually append keys at the end of
each strings.xml, so git marks a conflict there. Each conflict becomes upstream's lines first, then
the fork's. A key on both sides, or twice in the settled file, is refused: that one needs a person.

    python3 settle_strings.py FILE...        # git merge: "ours" is the fork, "theirs" is upstream

Exits 0 when every file was settled (and rewritten), 1 when any was refused (none is rewritten).
"""
import re
import sys

CONFLICT = re.compile(
    r"^<<<<<<< [^\n]*\n(?P<ours>.*?)(?:^\|\|\|\|\|\|\| [^\n]*\n.*?)?^=======\n(?P<theirs>.*?)^>>>>>>> [^\n]*\n",
    re.S | re.M,
)
NAME = re.compile(r'<(?:string|plurals|string-array)\b[^>]*\bname="([^"]+)"')


class Refused(Exception):
    pass


def settle(text: str) -> str:
    """The file with every conflict settled; raises Refused when a key would appear twice."""
    if not CONFLICT.search(text):
        raise Refused("no conflict markers")

    def one(m):
        ours, theirs = m.group("ours"), m.group("theirs")
        both = set(NAME.findall(ours)) & set(NAME.findall(theirs))
        if both:
            raise Refused("changed on both sides: " + ", ".join(sorted(both)))
        return theirs + ours

    settled = CONFLICT.sub(one, text)
    if re.search(r"^(<<<<<<<|=======|>>>>>>>)", settled, re.M):
        raise Refused("conflict markers left over")
    names = NAME.findall(settled)
    twice = sorted({n for n in names if names.count(n) > 1})
    if twice:
        raise Refused("duplicate keys: " + ", ".join(twice))
    return settled


def main(paths):
    settled, refused = {}, []
    for p in paths:
        with open(p, encoding="utf-8", newline="") as f:
            text = f.read()
        try:
            settled[p] = settle(text)
        except Refused as e:
            refused.append(f"{p}: {e}")
    if refused:
        print("Refused:\n  " + "\n  ".join(refused), file=sys.stderr)
        return 1
    for p, text in settled.items():
        with open(p, "w", encoding="utf-8", newline="") as f:
            f.write(text)
        print(f"settled {p}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
