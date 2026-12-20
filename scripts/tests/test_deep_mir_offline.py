"""Offline extractor regression checks."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from deep_mir import extract


class MirOfflineTest(unittest.TestCase):
    def test_cleanup_unwind_drop_then_resume(self):
        data = b'''fn cleanup_example(_1: String, _2: String) -> () {
    bb0: {
        drop(_1) -> [return: bb1, unwind: bb2];
    }
    bb1: {
        return;
    }
    bb2 (cleanup): {
        drop(_2) -> [return: bb3, unwind terminate(cleanup)];
    }
    bb3 (cleanup): {
        resume;
    }
}
'''
        blocks = extract(data)['functions'][0]['blocks']
        self.assertEqual(blocks[0]['successors'], ['bb1', 'bb2'])
        self.assertEqual(blocks[0]['unwind'], 'bb2')
        self.assertTrue(blocks[2]['cleanup'])
        self.assertEqual(blocks[2]['successors'], ['bb3'])
        self.assertEqual(blocks[2]['unwind'], 'terminate')
        self.assertEqual(blocks[2]['drop_candidate_line'], 9)
        self.assertEqual(blocks[2]['events'][0], ['drop', 9, '_2'])
        self.assertTrue(blocks[3]['cleanup'])
        self.assertEqual(blocks[3]['exit'], 'resume')

    def test_unknown_lines_do_not_create_edges(self):
        data = (b"fn f() -> () {\n    bogus;\n    bb0: {\n"
                b"        bogus -> bb0;\n        return;\n    }\n}\n")
        result = extract(data)
        self.assertEqual(result['unclassified_lines'], [2, 4])
        self.assertFalse(result['functions'][0]['blocks'][0]['successors'])
        with self.assertRaises(ValueError):
            extract(data.replace(b'        return;\n', b''))

    def test_malformed_switch_target_cannot_disappear(self):
        data = (b"fn f(_1: bool) -> () {\n    bb0: {\n"
                b"        switchInt(copy _1) -> [0: bb1, otherwise: invalid];\n"
                b"    }\n    bb1: {\n        return;\n    }\n}\n")
        with self.assertRaisesRegex(ValueError, 'invalid MIR switch'):
            extract(data)

    def test_duplicate_blocks_are_rejected(self):
        data = b'''fn duplicate() -> () {
    bb0: {
        return;
    }
    bb0: {
        return;
    }
}
'''
        with self.assertRaisesRegex(ValueError, 'duplicate or dangling MIR block'):
            extract(data)

    def test_unsupported_drop_and_multiple_goto_arrows(self):
        data = b"""fn f() -> () {
    bb0: {
        drop(_1);
        return;
    }
}
"""
        result = extract(data)
        self.assertEqual(result['unclassified_lines'], [3])
        self.assertEqual(result['functions'][0]['blocks'][0]['events'], [])
        with self.assertRaisesRegex(ValueError, 'invalid MIR goto'):
            extract(data.replace(b'return;', b'goto -> bogus -> bb0;'))

    def test_type_name_is_not_a_local_and_call_records_move(self):
        data = b"""fn f() -> () {
    bb0: {
        _2 = &_1;
        _3 = copy (_1.0: _2);
        _4 = f(move _2) -> [return: bb1, unwind continue];
    }
    bb1: {
        return;
    }
}
"""
        block = extract(data)['functions'][0]['blocks'][0]
        self.assertEqual(block['local_def_use'], [['_2', 3, 5]])
        self.assertEqual(block['events'], [['borrow', 3, '_1'], ['call', 5, '_4'],
                                           ['move', 5, '_2']])

    def test_unknown_assignment_bad_drop_and_shadowed_callee(self):
        data = b"""fn f() -> () {
    bb0: {
        _1 = bogus;
        _2 = copy _1;
        drop(_1) -> bogus -> bb1;
        _2 = const 1_i32;
        _3 = _2() -> [return: bb1, unwind continue];
    }
    bb1: {
        return;
    }
}
"""
        result = extract(data)
        self.assertEqual(result['unclassified_lines'], [3, 5])
        block = result['functions'][0]['blocks'][0]
        self.assertEqual(block['events'], [['call', 7, '_3']])
        self.assertEqual(block['local_def_use'], [])
        self.assertNotIn('drop_candidate_line', block)

    def test_generic_call_only_uses_value_operands(self):
        data = b"""fn f(_1: String) -> () {
    bb0: {
        _2 = const 1_i32;
        _0 = consume::<_2>(move _1) -> [return: bb1, unwind continue];
    }
    bb1: {
        return;
    }
}
"""
        for ty in (b'_2', b'Option<_2>'):
            block = extract(data.replace(b'<_2>', b'<' + ty + b'>'))['functions'][0]['blocks'][0]
            self.assertEqual(block['live_in_candidates'], [['_1', 4]])
            self.assertEqual(block['local_def_use'], [])
