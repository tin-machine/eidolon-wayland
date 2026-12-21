import unittest

from deep_flow import summarize
from deep_jni import refine


class LinkTest(unittest.TestCase):
    listing = b"""class demo.A {
  public native void run(int);
    descriptor: (I)V
}
"""

    def setUp(self):
        self.graph = dict(kotlin=dict(functions=[dict(jni_name='Java_demo_A_run')]),
                          rust=dict(functions=[dict(name='Java_demo_A_run__I')]))

    def test_long(self):
        refine(self.graph, [self.listing])
        self.assertEqual(self.graph['jni_candidates'], [
            dict(kotlin=0, rust=0, descriptor='(I)V', resolution='long_name_candidate')])
        self.assertFalse(self.graph['external_revision_verified'])

    def test_overload(self):
        refine(self.graph, [self.listing.replace(b'}', b'  public native void run();\n    descriptor: ()V\n}')])
        self.assertFalse(self.graph['jni_candidates'])
        self.assertEqual(self.graph['jni_unresolved'][0]['reason'], 'ambiguous_source_or_overload')

    def test_nonstatic_listing_keeps_only_unique_direct_name_evidence(self):
        owner = 'io/github/tinmachine/eidolon/NativeBridge'
        symbol = 'Java_' + owner.replace('/', '_') + '_nativeDestroy'
        declaration = dict(name='nativeDestroy', jvm_owner=owner, jni_name=symbol,
                           jvm_static=True, kotlin_types=['Long', 'Int'])
        direct = dict(name=symbol, export=dict(
            parameters=['EnvUnowned', 'JClass', 'jlong'], **{'return': 'jint'}))
        call = dict(caller=1, resolution='k2_ir_reference', candidates=[0], candidate_count=1,
                    offset=10, ir_end=18, argument_offsets=[3, 14], nested=False,
                    suspend=False, result_type='kotlin.Int')
        listing = b'''class io.github.tinmachine.eidolon.NativeBridge {
  public static native int nativeDestroy(long);
    descriptor: (J)I
}
'''
        instance = listing.replace(b'static ', b'')
        for label, evidence, targets, flags, transfers in [
                ('static direct', listing, [direct], [True], [[[14, 2]]]),
                ('nonstatic direct', instance, [direct], [False], []),
                ('nonstatic macro', instance, [dict(direct, macro='status_entry')], [], []),
                ('nonstatic namesake', instance, [direct, dict(name=symbol, export=None)], [], [])]:
            with self.subTest(label=label):
                graph = dict(rust=dict(functions=targets), kotlin=dict(
                    functions=[declaration, dict(name='caller', start=0, end=20)], calls=[call]))
                refine(graph, [evidence])
                summarize(graph)
                self.assertEqual([r['javap_static'] for r in graph['jni_candidates']], flags)
                self.assertEqual([r['argument_to_rust'] for r in graph['jni_flow_candidates']], transfers)
                self.assertEqual(bool(graph['jni_unresolved']), not flags)
                if flags:
                    self.assertEqual(graph['jni_candidates'][0]['resolution'], 'short_name_candidate')
                    self.assertEqual(graph['jni_candidates'][0]['rust'], 0)
                if flags == [False]:
                    observation = graph['jni_candidates'][0]
                    self.assertTrue(observation['name_only'])
                    self.assertEqual(observation['reason'], 'jvm_static_mismatch')
                    self.assertTrue({'rust_shape', 'arguments', 'return_candidate'}.isdisjoint(
                        observation))

    def test_variant(self):
        with self.assertRaises(ValueError):
            refine(self.graph, [self.listing, self.listing])

    def test_wrong_descriptor(self):
        refine(self.graph, [self.listing.replace(b'(I)', b'(J)')])
        self.assertFalse(self.graph['jni_candidates'])
