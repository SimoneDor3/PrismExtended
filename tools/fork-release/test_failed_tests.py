import os
import tempfile
import unittest

from failed_tests import failed

XML = """<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="com.prism.music.CastNoRunAheadTest" tests="3" failures="1" errors="1">
  <testcase name="passes" classname="com.prism.music.CastNoRunAheadTest" time="0.1"/>
  <testcase name="timesOut" classname="com.prism.music.CastNoRunAheadTest" time="15"><failure message="x">x</failure></testcase>
  <testcase name="throws" classname="com.prism.music.CastNoRunAheadTest" time="1"><error message="y">y</error></testcase>
</testsuite>
"""


class FailedTests(unittest.TestCase):
    def test_failures_and_errors_but_not_passes(self):
        with tempfile.TemporaryDirectory() as d:
            with open(os.path.join(d, "TEST-a.xml"), "w", encoding="utf-8") as f:
                f.write(XML)
            self.assertEqual(failed(d), [
                "com.prism.music.CastNoRunAheadTest.timesOut",
                "com.prism.music.CastNoRunAheadTest.throws",
            ])

    def test_no_results_means_nothing_to_rerun(self):
        with tempfile.TemporaryDirectory() as d:
            self.assertEqual(failed(d), [])


if __name__ == "__main__":
    unittest.main()
