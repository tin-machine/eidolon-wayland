import unittest

from deep_mir import extract


class MirTest(unittest.TestCase):
    def test_branches(self):
        data = b"""fn choose(_1: bool) -> bool {
    bb0: {
        _2 = copy _1;
        switchInt(copy _2) -> [0: bb1, otherwise: bb2];
    }
    bb1: {
        goto -> bb2;
    }
    bb2: {
        return;
    }
}
"""
        block = extract(data)['functions'][0]['blocks'][0]
        self.assertEqual(block['successors'], ['bb1', 'bb2'])
        self.assertEqual(block['local_def_use'], [['_2', 3, 4]])
        with self.assertRaises(ValueError):
            extract(data.replace(b'otherwise: bb2', b'otherwise: bb3'))

    def test_unknown(self):
        with self.assertRaises(ValueError):
            extract(b'unknown')


if __name__ == '__main__':
    unittest.main()
