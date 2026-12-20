"""Offline extractor regression checks."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from deep_jvm import extract


class OfflineJvmTest(unittest.TestCase):
    def test_non_java_jvm_names(self):
        result = extract(b"""class demo.A {
  public native void hello  world();
    descriptor: ()V
  public native void 1run();
    descriptor: ()V
  public void use();
    descriptor: ()V
         1: invokevirtual #7 // Method "hello  world":()V
}
""")
        hello, ambiguous, caller = result['methods']
        self.assertEqual(hello['name'], 'hello  world')
        self.assertEqual(hello['jni_candidates'][0], 'Java_demo_A_hello_00020_00020world')
        self.assertEqual(ambiguous['jni_candidates'], [])
        self.assertEqual(caller['calls'][0]['name'], hello['name'])

    def test_default_package_static_native_method_named_like_class(self):
        result = extract('''public class A {
  public static native void A();
    descriptor: ()V
}
'''.encode())
        method = result['methods'][0]
        self.assertEqual(method['name'], 'A')
        self.assertEqual(method['jni_candidates'], ['Java_A_A', 'Java_A_A__'])

    def test_return_types_are_not_modifiers(self):
        result = extract(b"""class A {
  public final native use();
    descriptor: ()Lnative;
  public static native native create();
    descriptor: ()Lnative;
  public static read();
    descriptor: ()Lstatic;
}
""")
        plain, factory, reader = result['methods']
        self.assertNotIn('jni_candidates', plain)
        self.assertIn('jni_candidates', factory)
        self.assertTrue(factory['static'])
        self.assertFalse(reader['static'])

    def test_array_clone_owner_quotes_are_removed(self):
        result = extract('''public class demo.A {
  public void use();
    descriptor: ()V
         1: invokevirtual #7 // Method "[I".clone:()Ljava/lang/Object;
}
'''.encode())
        call = result['methods'][0]['calls'][0]
        self.assertEqual(call['owner'], '[I')
        self.assertEqual(call['name'], 'clone')

    def test_static_initializer_constructor_and_interface_call(self):
        result = extract('''public class demo.A {
  static {};
    descriptor: ()V
  public demo.A();
    descriptor: ()V
  public void use();
    descriptor: ()V
         1: invokeinterface #4,  1 // InterfaceMethod demo/I.run:()V
}
'''.encode())
        initializer, constructor, caller = result['methods']
        self.assertEqual(initializer['name'], '<clinit>')
        self.assertTrue(initializer['static'])
        self.assertEqual(constructor['name'], '<init>')
        self.assertEqual(caller['calls'][0]['opcode'], 'invokeinterface')
        self.assertEqual(caller['calls'][0]['descriptor'], '()V')
        self.assertEqual(caller['calls'][0]['owner'], 'demo/I')

    def test_javap_package_private_constructors_with_type_parameters(self):
        result = extract('''Compiled from "A.java"
class A {
  A();
    descriptor: ()V
  <T extends java.lang.Comparable<T>> A(T);
    descriptor: (Ljava/lang/Comparable;)V
  public static native void A();
    descriptor: ()V
}
'''.encode())
        no_args, generic, native = result['methods']
        self.assertEqual(no_args['name'], '<init>')
        self.assertEqual(generic['name'], '<init>')
        self.assertEqual(native['name'], 'A')

    def test_unicode_jni_name(self):
        result = extract('''public class demo.A {
  public native void é();
    descriptor: ()V
}
'''.encode())
        self.assertEqual(result['methods'][0]['jni_candidates'],
                         ['Java_demo_A__000e9', 'Java_demo_A__000e9__'])


if __name__ == '__main__':
    unittest.main()
