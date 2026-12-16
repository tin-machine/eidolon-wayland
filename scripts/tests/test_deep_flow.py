"""Unit tests for partial evidence; no compiler installation required."""
import sys
from pathlib import Path
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
try:
    from deep_flow import summarize
    from deep_mir import attach
    from deep_jni import check_shape
finally:
    sys.path.pop(0)


class FlowTests(unittest.TestCase):
    def test_mir_branches_and_cleanup_are_separate(self):
        graph = {'rust': {'functions': [dict(name='send', path='native/model/src/session.rs')]},
                 'kotlin': {'calls': []}, 'jni_candidates': []}
        attach(graph, b"""fn session::send(_1: String) -> () {
    bb0: {
        _2 = &_1;
        _3 = copy _2;
        _0 = transmit(move _1) -> [return: bb1, unwind: bb2];
    }
    bb1: {
        return;
    }
    bb2 (cleanup): {
        drop(_3) -> [return: bb3, unwind terminate(cleanup)];
    }
    bb3 (cleanup): {
        resume;
    }
}
""", 'native/model/src')
        summarize(graph)
        f = graph['rust']['functions'][0]['mir_candidate']
        self.assertEqual(f['events'], dict(borrow=1, move=1, call=1, drop=1))
        self.assertEqual(f['cleanup_blocks'], 2)
        self.assertEqual(f['unwind_edges'], 2)
        blocks = graph['mir']['by_rust_index']['0']['blocks']
        self.assertEqual(blocks[0]['unwind'], 'bb2')
        self.assertEqual(blocks[0]['local_def_use'], [['_2', 3, 4]])

    def test_jni_mismatch_and_async_boundary(self):
        abi = dict(parameters=['EnvUnowned', 'JClass', 'jint'], **{'return': 'jlong'})
        self.assertEqual(check_shape(abi, '(J)J'), 'mismatch')
        graph = {'kotlin': {'functions': [dict(path='X.kt', start=0, end=500, jvm_static=True)],
            'ir_events': [dict(kind='suspend', start=20, path='X.kt', operands=[]),
                          dict(kind='try', start=40, path='X.kt', operands=['41', '70', '60'])],
            'calls': [dict(caller=0, candidates=[0], resolution='k2_ir_reference',
                           argument_offsets=[12, 23], offset=13, nested=True, result_type='kotlin.Long')]},
            'jni_candidates': [dict(kotlin=0, rust=4, arguments=[[0, 2]],
                                    rust_shape=check_shape(abi, '(I)J'), return_candidate=True)]}
        summarize(graph)
        summary = graph['kotlin_flow']['by_kotlin_index']['0']
        self.assertEqual(summary['control'], [['exception', 41, 60], ['finally', 41, 70]])
        self.assertEqual(summary['exits'], [['suspend', 20]])
        self.assertEqual(graph['jni_flow_candidates'][0]['argument_to_rust'], [[23, 2]])
        self.assertTrue(graph['jni_flow_candidates'][0]['nested'])
