import unittest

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

    def test_variant(self):
        with self.assertRaises(ValueError):
            refine(self.graph, [self.listing, self.listing])

    def test_wrong_descriptor(self):
        refine(self.graph, [self.listing.replace(b'(I)', b'(J)')])
        self.assertFalse(self.graph['jni_candidates'])
