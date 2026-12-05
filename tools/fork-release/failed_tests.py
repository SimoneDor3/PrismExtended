"""The tests that failed in a Gradle test run, one `Class.method` per line, for rerunning only those.

    python failed_tests.py [RESULTS_DIR]     # default app/build/test-results/testDebugUnitTest
"""
import glob
import os
import sys
import xml.etree.ElementTree as ET


def failed(results_dir):
    out = []
    for f in sorted(glob.glob(os.path.join(results_dir, "*.xml"))):
        for tc in ET.parse(f).iter("testcase"):
            if tc.find("failure") is not None or tc.find("error") is not None:
                out.append(f"{tc.get('classname')}.{tc.get('name')}")
    return out


if __name__ == "__main__":
    print("\n".join(failed(sys.argv[1] if len(sys.argv) > 1 else "app/build/test-results/testDebugUnitTest")))
