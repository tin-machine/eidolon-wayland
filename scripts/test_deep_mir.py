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
        blocks = extract(data)['functions'][0]['blocks']
        self.assertEqual(blocks[1]['successors'], ['bb2'])
        block = blocks[0]
        self.assertEqual(block['successors'], ['bb1', 'bb2'])
        self.assertEqual(block['local_def_use'], [['_2', 3, 4]])
        with self.assertRaises(ValueError):
            extract(data.replace(b'otherwise: bb2', b'otherwise: bb3'))

    def test_unknown(self):
        with self.assertRaises(ValueError):
            extract(b'unknown')

    def test_unsupported_body_line_is_reported(self):
        result = extract(b'''fn unsupported() -> () {
    bb0: {
        bogus;
        return;
    }
}
''')
        self.assertIn(3, result['unclassified_lines'])

    def test_no_supported_terminator(self):
        with self.assertRaisesRegex(ValueError, 'no supported MIR function bodies'):
            extract(b"fn f() -> () {\n    bb0: {\n        bogus;\n    }\n}\n")

    def test_invalid_goto_is_rejected(self):
        with self.assertRaisesRegex(ValueError, 'invalid MIR goto successor'):
            extract(b'''fn invalid_goto() -> () {
    bb0: {
        goto -> invalid;
    }
}
''')


if __name__ == '__main__':
    unittest.main()
