"""python3 -m unittest discover tools/fork-release"""
import unittest

from settle_strings import Refused, settle

HEAD = '<resources>\n    <string name="a">A</string>\n'
TAIL = "</resources>\n"


def conflict(ours, theirs, base=None):
    mid = f"||||||| base\n{base}" if base is not None else ""
    return f"{HEAD}<<<<<<< HEAD\n{ours}{mid}=======\n{theirs}>>>>>>> v1.8.8.6\n{TAIL}"


FORK = '    <string name="podcast_new">New</string>\n'
UP = '    <string name="eq_reset">Reset</string>\n'


class SettleStrings(unittest.TestCase):
    def test_upstream_first_then_the_fork(self):
        self.assertEqual(settle(conflict(FORK, UP)), HEAD + UP + FORK + TAIL)

    def test_a_diff3_base_section_is_dropped(self):
        self.assertEqual(settle(conflict(FORK, UP, base="")), HEAD + UP + FORK + TAIL)

    def test_a_key_changed_on_both_sides_is_refused(self):
        with self.assertRaises(Refused):
            settle(conflict('    <string name="x">fork</string>\n', '    <string name="x">upstream</string>\n'))

    def test_a_key_already_in_the_file_is_refused(self):
        with self.assertRaises(Refused):
            settle(conflict('    <string name="a">again</string>\n', UP))

    def test_plurals_count_as_keys(self):
        with self.assertRaises(Refused):
            settle(conflict('    <plurals name="songs">\n', '    <plurals name="songs">\n'))

    def test_a_file_without_conflicts_is_refused(self):
        with self.assertRaises(Refused):
            settle(HEAD + TAIL)


if __name__ == "__main__":
    unittest.main()
