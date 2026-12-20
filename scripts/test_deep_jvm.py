import unittest

from deep_jvm import extract


class JvmTest(unittest.TestCase):
    def test_overloads_and_calls(self):
        result = extract(b"""public final class demo.A_B {
  public native void foo(int);
    descriptor: (I)V
  public native void foo(java.lang.String[]);
    descriptor: ([Ljava/lang/String;)V
  public void use();
    descriptor: ()V
         1: invokevirtual #16 // Method foo:(I)V
         4: invokedynamic #17 // InvokeDynamic #0:x:()V
}
""")
        first, second, caller = result['methods']
        self.assertEqual(first['jni_candidates'][1], 'Java_demo_A_1B_foo__I')
        self.assertEqual(second['jni_candidates'][1],
                         'Java_demo_A_1B_foo___3Ljava_lang_String_2')
        self.assertEqual(caller['calls'][0]['descriptor'], '(I)V')
        self.assertEqual(result['unsupported_invocations'], [9])

    def test_reject_concatenation(self):
        with self.assertRaises(ValueError):
            extract(b'class A {\n}\nclass B {\n}\n')


if __name__ == '__main__':
    unittest.main()
