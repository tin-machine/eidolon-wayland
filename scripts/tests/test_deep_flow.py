"""Unit tests for partial evidence; no compiler installation required."""
import base64
import sys
from pathlib import Path
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
try:
    from deep_flow import summarize
    from deep_mir import attach
    from deep_jni import check_shape, refine
    from deep_evidence import kotlin_references
finally:
    sys.path.pop(0)


class FlowTests(unittest.TestCase):
    def handle_graph(self, replace=None, *, extra_rows=(), instance=None, omit_file=None,
                     define_end=45, create_end=45, create_args='17,43', destroy_args='57,84',
                     destroy_suspend='false', destroy_end=86, local_end=86, read_end=85,
                     caller_start=0, with_valid_caller=False, create_suspend='false',
                     extra_rust=(), extra_mir=b'', create_tag=(), destroy_tag=(),
                     normal_unwind=b'unwind terminate(abi)', destroy_syntax_end=86):
        owner = 'io/github/tinmachine/eidolon/NativeBridge'
        prefix = 'Java_' + owner.replace('/', '_') + '_'
        functions = [dict(name='use', path='Use.kt', start=caller_start, offset=4, end=110)]
        rust = []
        for name, start, types, parameter, result in (
                ('nativeCreate', 0, ['String', 'Long'], 'JString', 'jlong'),
                ('nativeDestroy', 50, ['Long', 'Int'], 'jlong', 'jint')):
            functions.append(dict(name=name, path='NativeBridge.kt', start=start,
                                  offset=start + 12, end=start + 45, jvm_static=True,
                                  jvm_owner=owner, jni_name=prefix + name, kotlin_types=types))
            rust.append(dict(name=prefix + name, path='native/model/src/bridge.rs',
                             export={'parameters': ['EnvUnowned', 'JClass', parameter],
                                     'return': result}))
        kotlin = dict(functions=functions, sources={'Use.kt': 'a', 'NativeBridge.kt': 'b'},
                      calls=[dict(caller=0, offset=offset, nested=False, resolution='unresolved',
                                  candidates=[], candidate_count=0, syntax_end=end)
                             for offset, end in ((30, 45), (70, destroy_syntax_end))])
        graph = dict(kotlin=kotlin, rust=dict(functions=rust + list(extra_rust)))
        rows = [('file', 'Use.kt'), ('file', 'NativeBridge.kt'),
                ('define', 'Use.kt', 12, define_end, 30),
                ('call', 'Use.kt', 30, create_end, *create_tag,
                 'NativeBridge.kt', 0, 'nativeCreate',
                 'kotlin.Long', create_suspend, create_args),
                ('call', 'Use.kt', 70, destroy_end, *destroy_tag,
                 'NativeBridge.kt', 50, 'nativeDestroy',
                 'kotlin.Int', destroy_suspend, destroy_args),
                ('local_argument', 'Use.kt', 70, local_end, 1, 84, 12, 30, caller_start),
                ('read', 'Use.kt', 84, read_end, 12)]
        if with_valid_caller:
            # Same spelling and offsets in a different file, with complete creation slots.
            functions.append(dict(functions[0], path='Other.kt'))
            kotlin['sources']['Other.kt'] = 'c'
            kotlin['calls'] += [dict(c, caller=3) for c in kotlin['calls']]
            for kind, path, *fields in rows.copy():
                if path != 'Use.kt':
                    continue
                if kind == 'call' and fields[0] == 30:
                    fields[-1] = '17,43'
                rows.append((kind, 'Other.kt', *fields))
        rows.extend(extra_rows)
        kotlin_references(kotlin, [b'\t'.join(base64.b64encode(str(x).encode()) for x in row)
                                   for row in rows if row[:2] != ('file', omit_file)])
        listing = b"""class io.github.tinmachine.eidolon.NativeBridge {
  public static native long nativeCreate(java.lang.String);
    descriptor: (Ljava/lang/String;)J
  public static native int nativeDestroy(long);
    descriptor: (J)I
}
"""
        if instance:
            header = b'static native ' + instance
            self.assertIn(header, listing)
            listing = listing.replace(header, b'native ' + instance)
        refine(graph, [listing])
        # Synthetic model fixture, not MIR captured from the product bridge.
        mir = b"""fn bridge::PREFIXnativeCreate(_1: EnvUnowned, _2: JClass, _3: JString) -> i64 {
    bb0: {
        _0 = const 17_i64;
        return;
    }
}
fn bridge::PREFIXnativeDestroy(_1: EnvUnowned, _2: JClass, _3: i64) -> i32 {
    let mut _4: RuntimeHandle;
    bb0: {
        _4 = RuntimeHandle { handle: copy _3 };
        drop(_1) -> [return: bb1, unwind: bb2];
    }
    bb1: {
        drop(_4) -> [return: bb3, NORMAL_UNWIND];
    }
    bb2 (cleanup): {
        drop(_4) -> [return: bb4, unwind terminate(cleanup)];
    }
    bb3: {
        _0 = const 0_i32;
        return;
    }
    bb4 (cleanup): {
        resume;
    }
}
""".replace(b'PREFIX', prefix.encode()).replace(b'NORMAL_UNWIND', normal_unwind)
        if replace:
            self.assertIn(replace[0], mir)
            mir = mir.replace(*replace)
        attach(graph, mir + extra_mir, 'native/model/src')
        return graph

    def test_runtime_handle_normal_and_unwind_evidence(self):
        graph = self.handle_graph()
        summarize(graph)
        flow = graph['jni_handle_flow']
        self.assertTrue(flow['candidate_only'])
        self.assertEqual(flow['unresolved'], [])
        self.assertEqual(len(flow['candidates']), 1)
        row = flow['candidates'][0]
        self.assertEqual((row['caller'], row['path'], row['definition_offset'],
                          row['create_call_offset'], row['destroy_call_offset'], row['read_offset']),
                         (0, 'Use.kt', 12, 30, 70, 84))
        self.assertEqual((row['create_rust'], row['destroy_rust']), (0, 1))
        mir = row['mir']
        self.assertEqual((mir['result_line'], mir['return_line'], mir['parameter'],
                          mir['input_place'], mir['carrier'], mir['pack_line']),
                         (3, 4, 2, '_3', '_4', 10))
        self.assertEqual(mir['paths']['normal'], dict(blocks=['bb0', 'bb1', 'bb3'],
                         drop_line=14, exit_line=21, exit='return', unwind_from_line=None))
        self.assertEqual(mir['paths']['unwind'], dict(blocks=['bb0', 'bb2', 'bb4'],
                         drop_line=17, exit_line=24, exit='resume', unwind_from_line=11))

    def assert_no_handle(self, graph):
        summarize(graph)
        self.assertEqual(graph['jni_handle_flow']['candidates'], [])
        self.assertTrue(graph['jni_handle_flow']['unresolved'])

    def test_same_named_mir_or_nonexport_declaration_blocks_handle_join(self):
        prefix = 'Java_io_github_tinmachine_eidolon_NativeBridge_'
        for index, method, parameter, result in (
                (0, 'nativeCreate', 'JString', 'i64'),
                (1, 'nativeDestroy', 'i64', 'i32')):
            name = prefix + method
            # bridge:: may be an inline non-export in lib.rs. The actual export
            # in bridge.rs may belong to #[path="bridge.rs"] mod api instead.
            shadow = dict(name=name, path='native/model/src/lib.rs', export=None)
            body = (f'fn api::{name}(_1: EnvUnowned, _2: JClass, _3: {parameter}) -> {result} {{\n'
                    '    bb0: {\n'
                    f'        _0 = const 0_{result};\n'
                    '        return;\n    }\n}\n').encode()
            for declarations, other_body in (([shadow], body), ([], body), ([shadow], b'')):
                with self.subTest(method=method, declaration=bool(declarations),
                                  body=bool(other_body)):
                    graph = self.handle_graph(extra_rust=declarations, extra_mir=other_body)
                    self.assertEqual(len(graph['jni_candidates']), 2)
                    self.assertEqual(graph['mir']['ambiguous_jni_names'], [name])
                    self.assertNotIn(str(index), graph['mir']['by_rust_index'])
                    self.assertIn(str(1 - index), graph['mir']['by_rust_index'])
                    self.assert_no_handle(graph)
                    self.assertEqual(graph['jni_handle_flow']['unresolved'], [dict(
                        endpoint=method, reason='ambiguous_wrapper_identity')])

    def test_handle_requires_k2_file_records_for_both_ends(self):
        for missing in ('Use.kt', 'NativeBridge.kt'):
            with self.subTest(missing=missing):
                graph = self.handle_graph(omit_file=missing)
                kotlin = graph['kotlin']
                self.assertNotIn(missing, kotlin['k2_files'])
                self.assertEqual([c['resolution'] for c in kotlin['calls']],
                                 ['unresolved', 'unresolved'])
                self.assertEqual([c['candidates'] for c in kotlin['calls']], [[], []])
                self.assert_no_handle(graph)
                self.assertEqual(graph['jni_flow_candidates'], [])
                self.assertTrue(graph['kotlin_flow']['by_kotlin_index']['0']['unmatched_ir_call'])

    def test_handle_requires_both_javap_methods_to_be_static(self):
        for method in (b'long nativeCreate', b'int nativeDestroy'):
            with self.subTest(method=method):
                graph = self.handle_graph(instance=method)
                self.assertEqual(len(graph['jni_candidates']), 2)
                self.assertEqual(sum(link['javap_static'] for link in graph['jni_candidates']), 1)
                self.assert_no_handle(graph)
                expected = ([(2, [[84, 2]])] if method == b'long nativeCreate'
                            else [(1, [[43, 2]])])
                self.assertEqual([(r['kotlin'], r['argument_to_rust'])
                                  for r in graph['jni_flow_candidates']], expected)
                self.assertEqual(graph['jni_handle_flow']['unresolved'], [dict(
                    endpoint=method.split()[1].decode(), reason='missing_or_ambiguous_static_jni')])

    def test_handle_requires_consistent_k2_argument_ranges_from_tsv(self):
        for destroy_end, local_end, read_end in (
                (80, 86, 85),  # Only the call was shortened.
                (86, 87, 85),  # Both spans contain the read but disagree.
                (87, 86, 85),
                (80, 80, 85),  # Matching spans, argument outside the call.
                (86, 86, 87),  # The read starts inside but ends outside.
                (100, 100, 87),  # Inside IR, but past the syntax end of 86.
                (86, 86, 84),  # Empty read span.
                (86, 86, 83),  # Reversed read span.
                (85, 85, 86),  # Inside syntax, but past the IR call end.
                (111, 111, 85)):  # Call outside the enclosing function.
            with self.subTest(destroy_end=destroy_end, local_end=local_end, read_end=read_end):
                graph = self.handle_graph(destroy_end=destroy_end, local_end=local_end,
                                          read_end=read_end)
                self.assertEqual(graph['kotlin']['calls'][1]['ir_end'], destroy_end)
                self.assert_no_handle(graph)
                if destroy_end <= 84:
                    self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [1])
                else:
                    self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                     [dict(caller=0, reason='missing_same_local_argument')])

                if not 84 < read_end <= min(destroy_end, 86):
                    # Reject the entire destroy transfer, not just the handle join.
                    self.assertEqual([(r['kotlin'], r['argument_to_rust'])
                                      for r in graph['jni_flow_candidates']],
                                     [(1, [[43, 2]])])

    def test_direct_creation_read_bounds_are_scoped_to_the_source_file(self):
        rows = []
        for path, read_end in (('Use.kt', 46), ('Other.kt', 45)):
            rows.extend([('local_argument', path, 30, 55, 1, 43, 6, -1, 0),
                         ('read', path, 43, read_end, 6)])
        graph = self.handle_graph(create_end=55, define_end=55,
                                  with_valid_caller=True, extra_rows=rows)
        summarize(graph)
        # Both reads fit in IR. Only Other.kt ends at the exclusive syntax bound.
        self.assertEqual([(r['caller'], r['kotlin'], r['argument_to_rust'])
                          for r in graph['jni_flow_candidates']],
                         [(0, 2, [[84, 2]]), (3, 1, [[43, 2]]), (3, 2, [[84, 2]])])
        flow = graph['jni_handle_flow']
        self.assertEqual(flow['unresolved'], [dict(caller=0, reason='invalid_creation_range')])
        self.assertEqual([(r['caller'], r['path']) for r in flow['candidates']],
                         [(3, 'Other.kt')])

    def test_creation_read_bounds_without_local_argument(self):
        for call_end, bad_end, good_end in (
                (55, 46, 45),  # Past syntax versus exactly at the syntax end.
                (44, 45, 44),  # Past IR versus exactly at the IR end.
                (55, 43, 45),  # Empty read.
                (55, 42, 45)):  # Reversed read.
            with self.subTest(call_end=call_end, bad_end=bad_end):
                graph = self.handle_graph(create_end=call_end, define_end=55,
                    with_valid_caller=True, extra_rows=[
                        ('read', 'Use.kt', 43, bad_end, 6),
                        ('read', 'Other.kt', 43, good_end, 6)])
                summarize(graph)
                summaries = graph['kotlin_flow']['by_kotlin_index']
                for caller in ('0', '3'):
                    self.assertEqual([r[0] for r in summaries[caller]['direct_arguments']], [70])
                self.assertEqual([(r['caller'], r['kotlin'], r['argument_to_rust'])
                                  for r in graph['jni_flow_candidates']],
                                 [(0, 2, [[84, 2]]), (3, 1, [[43, 2]]), (3, 2, [[84, 2]])])
                flow = graph['jni_handle_flow']
                self.assertEqual(flow['unresolved'],
                                 [dict(caller=0, reason='invalid_creation_range')])
                self.assertEqual([(r['caller'], r['path']) for r in flow['candidates']],
                                 [(3, 'Other.kt')])

    def test_read_without_local_argument_is_scoped_to_its_caller(self):
        graph = self.handle_graph(create_end=55, define_end=55, extra_rows=[
            ('read', 'Use.kt', 43, 46, '@owner', 38, 50, 6)])
        graph['kotlin']['functions'].append(dict(name='inner', path='Use.kt',
                                                  start=38, offset=42, end=50))
        summarize(graph)
        summaries = graph['kotlin_flow']['by_kotlin_index']
        self.assertIn(['read', 6, 43], summaries['3']['data'])
        self.assertNotIn(['read', 6, 43], summaries['0']['data'])
        self.assertEqual([(r['kotlin'], r['argument_to_rust'])
                          for r in graph['jni_flow_candidates']],
                         [(1, [[43, 2]]), (2, [[84, 2]])])
        self.assertEqual(graph['jni_handle_flow']['unresolved'], [])
        self.assertEqual([r['caller'] for r in graph['jni_handle_flow']['candidates']], [0])

    def test_borrowed_read_bounds_follow_the_executing_ir_owner(self):
        outer = ('@owner', 0, 110)
        inner = ('@owner', 38, 50)
        both = [(1, [[43, 2]]), (2, [[84, 2]])]
        for read_owner, end, transfers, reason in (
                (outer, 46, both[1:], 'invalid_creation_range'),
                (outer, 45, both, 'incomplete_control'),
                (inner, 46, both, None)):
            with self.subTest(read_owner=read_owner, end=end):
                graph = self.handle_graph(create_end=55, define_end=55,
                    create_tag=outer, destroy_tag=outer, extra_rows=[
                        ('read', 'Use.kt', 43, end, *read_owner, 6)])
                graph['kotlin']['functions'].append(dict(name='inner', path='Use.kt',
                                                          start=38, offset=42, end=50))
                summarize(graph)
                summaries = graph['kotlin_flow']['by_kotlin_index']
                self.assertEqual([r[0] for r in summaries['0']['direct_arguments']], [70])
                self.assertNotIn(['read', 6, 43], summaries['0']['data'])
                self.assertEqual(summaries.get('3', {}).get('data', []),
                                 [['read', 6, 43]] if read_owner == inner else [])
                self.assertEqual(summaries['0'].get('incomplete_control', False),
                                 read_owner == outer)
                self.assertEqual([(r['kotlin'], r['argument_to_rust'])
                                  for r in graph['jni_flow_candidates']], transfers)
                flow = graph['jni_handle_flow']
                self.assertEqual(flow['unresolved'],
                                 [dict(caller=0, reason=reason)] if reason else [])
                self.assertEqual([r['caller'] for r in flow['candidates']],
                                 [] if reason else [0])

    def test_handle_requires_creation_inside_definition_from_tsv(self):
        for options in (
                dict(create_end=111),  # Call extends beyond the caller.
                dict(define_end=29),  # Definition ends before the initializer.
                dict(define_end=44),  # Initializer extends beyond the definition.
                dict(define_end=58),  # Definition overlaps the destroy receiver.
                dict(create_end=71, define_end=71),  # Both overlap destruction.
                dict(create_end=111, define_end=111),
                dict(create_args='11,43'),  # Receiver outside the definition.
                dict(create_args='31,43'),  # Receiver after the selector.
                dict(create_args='17,29'),  # Explicit argument before the selector.
                dict(create_args='17,30')):
            with self.subTest(options=options):
                graph = self.handle_graph(**options)
                self.assert_no_handle(graph)
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason='invalid_creation_range')])
        for options in (dict(create_end=43), dict(create_args='17,45')):
            with self.subTest(options=options):
                graph = self.handle_graph(**options)
                self.assert_no_handle(graph)
                self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [2])

    def test_jni_transfer_rejects_offsets_before_or_at_selector(self):
        for options, remaining in (
                (dict(destroy_args='57,12'), 1),  # Definition, not the argument read.
                (dict(destroy_args='57,70'), 1),
                (dict(destroy_args='71,84'), 1),  # Receiver after the selector.
                (dict(create_args='17,29'), 2),
                (dict(create_args='17,30'), 2),
                (dict(create_args='31,43'), 2)):
            with self.subTest(options=options):
                graph = self.handle_graph(**options)
                self.assert_no_handle(graph)
                self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [remaining])
                if remaining == 2:
                    self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                     [dict(caller=0, reason='invalid_creation_range')])
        graph = self.handle_graph()
        summarize(graph)
        self.assertEqual([(r['kotlin'], r['argument_to_rust'])
                          for r in graph['jni_flow_candidates']], [(1, [[43, 2]]), (2, [[84, 2]])])

    def test_jni_transfer_requires_arguments_inside_syntax_bounds(self):
        # Extended IR ends alone do not invalidate direct calls or get clipped.
        graph = self.handle_graph(create_end=55, define_end=55,
                                  destroy_end=100, local_end=100)
        summarize(graph)
        self.assertEqual([(r['kotlin'], r['call_end'], r['argument_to_rust'])
                          for r in graph['jni_flow_candidates']],
                         [(1, 55, [[43, 2]]), (2, 100, [[84, 2]])])
        self.assertEqual(graph['jni_handle_flow']['unresolved'], [])
        self.assertEqual([r['caller'] for r in graph['jni_handle_flow']['candidates']], [0])

        # Both the exclusive syntax end and positions beyond it are invalid.
        # The destroy read and local_argument still agree with the IR call.
        for options, remaining, reason in (
                (dict(create_end=55, define_end=55, create_args='17,45'),
                 2, 'invalid_creation_range'),
                (dict(create_end=55, define_end=55, create_args='17,50'),
                 2, 'invalid_creation_range'),
                (dict(destroy_syntax_end=84), 1, 'missing_same_local_argument'),
                (dict(destroy_syntax_end=80), 1, 'missing_same_local_argument')):
            with self.subTest(options=options):
                graph = self.handle_graph(**options)
                self.assert_no_handle(graph)
                self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [remaining])
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason=reason)])

    def test_jni_transfer_requires_caller_bounds(self):
        for options, remaining, reason in (
                (dict(destroy_args='57,120', destroy_end=130, local_end=130),
                 1, 'missing_same_local_argument'),
                (dict(destroy_end=111, local_end=111), 1, 'missing_same_local_argument'),
                (dict(create_end=111), 2, 'invalid_creation_range'),
                (dict(caller_start=2, create_args='1,43'), 2, 'invalid_creation_range'),
                (dict(caller_start=2, destroy_args='1,84'), 1, 'invalid_creation_range')):
            with self.subTest(options=options):
                graph = self.handle_graph(**options)
                self.assert_no_handle(graph)
                self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [remaining])
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason=reason)])
        # An exclusive call end may coincide with the exclusive caller end.
        graph = self.handle_graph(destroy_end=110, local_end=110)
        summarize(graph)
        self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [1, 2])
        self.assertEqual(len(graph['jni_handle_flow']['candidates']), 1)
        # Missing call-end evidence must not remove the caller bound.
        graph = self.handle_graph(destroy_args='57,110')
        del graph['kotlin']['calls'][1]['ir_end']
        self.assert_no_handle(graph)
        self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [1])

    def test_handle_rejects_missing_k2_argument_slots_from_tsv(self):
        for args in ('57,,84', '57,84,', ',57,84', '57,', ','):
            with self.subTest(args=args):
                with self.assertRaisesRegex(ValueError, 'missing K2 argument offset'):
                    self.handle_graph(destroy_args=args)
        with self.assertRaisesRegex(ValueError, 'missing K2 argument offset'):
            self.handle_graph(create_args='17,,43')
        # An empty field is a zero-argument observation, not a missing slot.
        graph = self.handle_graph(destroy_args='')
        self.assertEqual(graph['kotlin']['calls'][1]['argument_offsets'], [])
        self.assert_no_handle(graph)
        self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [1])

    def test_missing_creation_arguments_are_reported_per_caller(self):
        for args, reason in (('17,-1', 'missing_creation_argument_offset'),
                             ('-1,43', 'missing_creation_argument_offset'),
                             ('', 'creation_argument_count_mismatch'),
                             ('17', 'creation_argument_count_mismatch'),
                             ('17,43,44', 'creation_argument_count_mismatch')):
            for paired in (False, True):
                with self.subTest(args=args, paired=paired):
                    graph = self.handle_graph(create_args=args, with_valid_caller=paired)
                    self.assertEqual(graph['kotlin']['calls'][0]['resolution'], 'k2_ir_reference')
                    summarize(graph)
                    flow = graph['jni_handle_flow']
                    self.assertEqual(flow['unresolved'], [dict(caller=0, reason=reason)])
                    self.assertEqual([(r['caller'], r['path']) for r in flow['candidates']],
                                     [(3, 'Other.kt')] if paired else [])
                    self.assertEqual([(r['caller'], r['kotlin'])
                                      for r in graph['jni_flow_candidates']],
                                     [(0, 2)] + ([(3, 1), (3, 2)] if paired else []))

    def test_suspend_jni_callee_has_no_argument_or_return_transfer(self):
        for options, remaining in ((dict(create_suspend='true'), 2),
                                   (dict(destroy_suspend='true'), 1)):
            with self.subTest(options=options):
                graph = self.handle_graph(**options)
                self.assert_no_handle(graph)
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason='suspend_jni_callee')])
                self.assertEqual([(r['kotlin'], r['argument_to_rust'], r['return_to_call'])
                                  for r in graph['jni_flow_candidates']],
                                 [(remaining, [[43 if remaining == 1 else 84, 2]], True)])
        # A caller boundary does not invalidate either direct callee's ABI.
        graph = self.handle_graph(extra_rows=[('suspend', 'Use.kt', 51, 55)])
        self.assert_no_handle(graph)
        self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [1, 2])

    def test_exception_and_resume_gaps_preserve_other_caller_and_jni_transfers(self):
        owner = ('@owner', 0, 110)
        for rows, reason in (
                ([('try', 'Use.kt', 49, 91, *owner, 52, 56, '')],
                 'kotlin_exception_flow_not_resolved'),
                ([('try', 'Use.kt', 49, 91, *owner, 52, -1, '56')],
                 'kotlin_exception_flow_not_resolved'),
                ([('throw', 'Use.kt', 52, 56, *owner)],
                 'kotlin_exception_flow_not_resolved'),
                ([('suspend', 'Use.kt', 0, 110, *owner),
                  ('unmatched_ir_call', 'Use.kt', 0, 110, *owner)],
                 'kotlin_resume_flow_not_collected')):
            with self.subTest(rows=rows):
                graph = self.handle_graph(with_valid_caller=True, extra_rows=rows)
                summarize(graph)
                flow = graph['jni_handle_flow']
                self.assertEqual(flow['unresolved'], [dict(caller=0, reason=reason)])
                self.assertEqual([(r['caller'], r['path']) for r in flow['candidates']],
                                 [(3, 'Other.kt')])
                self.assertEqual(set(flow['candidates'][0]['mir']['paths']), {'normal', 'unwind'})
                self.assertEqual([(r['caller'], r['kotlin']) for r in graph['jni_flow_candidates']],
                                 [(0, 1), (0, 2), (3, 1), (3, 2)])

    def test_suspend_and_try_body_missing_keeps_both_gaps_and_direct_transfers(self):
        owner = ('@owner', 0, 110)
        graph = self.handle_graph(with_valid_caller=True, extra_rows=[
            ('try', 'Use.kt', 49, 91, *owner, -1, 56, ''),
            ('suspend', 'Use.kt', 51, 55, *owner)])
        summarize(graph)
        summary = graph['kotlin_flow']['by_kotlin_index']['0']
        self.assertEqual(summary['control'], [])
        self.assertEqual(summary['exits'], [['suspend', 51]])
        self.assertEqual(summary['unlocated_exception_boundaries'], [49])
        self.assertTrue(summary['incomplete_control'])
        flow = graph['jni_handle_flow']
        self.assertEqual(flow['unresolved'], [
            dict(caller=0, reason='kotlin_resume_flow_not_collected'),
            dict(caller=0, reason='kotlin_exception_flow_not_resolved')])
        self.assertEqual([r['caller'] for r in flow['candidates']], [3])
        self.assertEqual(set(flow['candidates'][0]['mir']['paths']), {'normal', 'unwind'})
        self.assertEqual([(r['caller'], r['call_offset'], r['kotlin'], r['rust'],
                           r['argument_to_rust'], r['return_to_call'])
                          for r in graph['jni_flow_candidates']],
                         [(0, 30, 1, 0, [[43, 2]], True),
                          (0, 70, 2, 1, [[84, 2]], True),
                          (3, 30, 1, 0, [[43, 2]], True),
                          (3, 70, 2, 1, [[84, 2]], True)])

    def test_suspend_in_try_with_finally_keeps_both_gaps_and_direct_transfers(self):
        owner = ('@owner', 0, 110)
        graph = self.handle_graph(with_valid_caller=True, extra_rows=[
            ('try', 'Use.kt', 49, 91, *owner, 50, 56, ''),
            ('suspend', 'Use.kt', 51, 55, *owner)])
        summarize(graph)
        summary = graph['kotlin_flow']['by_kotlin_index']['0']
        self.assertEqual(summary['control'], [['finally', 50, 56]])
        self.assertEqual(summary['exits'], [['suspend', 51]])
        flow = graph['jni_handle_flow']
        self.assertEqual(flow['unresolved'], [
            dict(caller=0, reason='kotlin_resume_flow_not_collected'),
            dict(caller=0, reason='kotlin_exception_flow_not_resolved')])
        self.assertEqual([r['caller'] for r in flow['candidates']], [3])
        self.assertEqual(set(flow['candidates'][0]['mir']['paths']), {'normal', 'unwind'})
        self.assertEqual([(r['caller'], r['kotlin']) for r in graph['jni_flow_candidates']],
                         [(0, 1), (0, 2), (3, 1), (3, 2)])

    def test_borrowed_try_and_suspend_keep_both_gaps_on_the_executing_owner(self):
        owner = ('@owner', 0, 110)
        graph = self.handle_graph(with_valid_caller=True, extra_rows=[
            ('try', 'Use.kt', 46, 56, *owner, 47, 52, ''),
            ('suspend', 'Use.kt', 48, 50, *owner)])
        graph['kotlin']['functions'].append(dict(name='inner', path='Use.kt',
                                                  start=46, offset=49, end=56))
        summarize(graph)
        summaries = graph['kotlin_flow']['by_kotlin_index']
        outer = summaries['0']
        self.assertTrue(outer['incomplete_control'])
        self.assertEqual(outer['unlocated_exception_boundaries'], [0])
        self.assertEqual(outer['exits'], [['suspend', 0]])
        self.assertEqual(outer['control'], [])
        inner = summaries.get('4', {})
        self.assertNotIn('incomplete_control', inner)
        self.assertNotIn('unlocated_exception_boundaries', inner)
        self.assertEqual(inner.get('control', []), [])
        self.assertEqual(inner.get('exits', []), [])
        flow = graph['jni_handle_flow']
        self.assertEqual(flow['unresolved'], [
            dict(caller=0, reason='kotlin_resume_flow_not_collected'),
            dict(caller=0, reason='kotlin_exception_flow_not_resolved')])
        self.assertEqual([(r['caller'], r['path']) for r in flow['candidates']],
                         [(3, 'Other.kt')])
        self.assertEqual(set(flow['candidates'][0]['mir']['paths']), {'normal', 'unwind'})
        self.assertEqual([(r['caller'], r['kotlin']) for r in graph['jni_flow_candidates']],
                         [(0, 1), (0, 2), (3, 1), (3, 2)])

    def test_borrowed_try_without_suspend_keeps_only_exception_gap(self):
        owner = ('@owner', 0, 110)
        graph = self.handle_graph(with_valid_caller=True, extra_rows=[
            ('try', 'Use.kt', 46, 56, *owner, 47, 52, '')])
        graph['kotlin']['functions'].append(dict(name='inner', path='Use.kt',
                                                  start=46, offset=49, end=56))
        summarize(graph)
        summaries = graph['kotlin_flow']['by_kotlin_index']
        outer = summaries['0']
        self.assertEqual(outer['unlocated_exception_boundaries'], [0])
        self.assertEqual(outer['control'], [])
        self.assertEqual(outer['exits'], [])
        inner = summaries.get('4', {})
        self.assertNotIn('unlocated_exception_boundaries', inner)
        self.assertEqual(inner.get('control', []), [])
        flow = graph['jni_handle_flow']
        self.assertEqual(flow['unresolved'], [
            dict(caller=0, reason='kotlin_exception_flow_not_resolved')])
        self.assertEqual([(r['caller'], r['path']) for r in flow['candidates']],
                         [(3, 'Other.kt')])
        self.assertEqual([(r['caller'], r['kotlin']) for r in graph['jni_flow_candidates']],
                         [(0, 1), (0, 2), (3, 1), (3, 2)])

    def test_handle_rejects_unknown_suspend_flags_from_tsv(self):
        for flag in ('unknown', '', 'False'):
            with self.subTest(flag=flag):
                with self.assertRaisesRegex(ValueError, 'invalid K2 suspend flag'):
                    self.handle_graph(destroy_suspend=flag)

    def test_handle_abi_termination_after_cleanup_drop(self):
        graph = self.handle_graph((b'resume;', b'terminate(abi);'))
        summarize(graph)
        flow = graph['jni_handle_flow']
        self.assertEqual(flow['unresolved'], [])
        self.assertEqual(len(flow['candidates']), 1)
        paths = flow['candidates'][0]['mir']['paths']
        self.assertEqual(paths['normal']['exit'], 'return')
        self.assertEqual(paths['unwind'], dict(blocks=['bb0', 'bb2', 'bb4'],
                         drop_line=17, exit_line=24, exit='terminate(abi)', unwind_from_line=11))
        self.assertEqual(graph['mir']['unclassified_lines'], 0)

    def test_handle_accepts_only_shared_abi_exit_for_normal_drop_unwind(self):
        # rustc 1.95 can route both a panic in the normal carrier drop
        # and the end of independent guard cleanup to one ABI terminator.
        abi = (b'resume;', b'terminate(abi);')
        graph = self.handle_graph(abi, normal_unwind=b'unwind: bb4')
        summarize(graph)
        flow = graph['jni_handle_flow']
        self.assertEqual(flow['unresolved'], [])
        self.assertEqual(len(flow['candidates']), 1)
        paths = flow['candidates'][0]['mir']['paths']
        self.assertEqual(paths['normal'], dict(blocks=['bb0', 'bb1', 'bb3'],
                         drop_line=14, exit_line=21, exit='return', unwind_from_line=None,
                         drop_unwind_target='bb4'))
        self.assertEqual(paths['unwind'], dict(blocks=['bb0', 'bb2', 'bb4'],
                         drop_line=17, exit_line=24, exit='terminate(abi)', unwind_from_line=11))
        for target, edit in (
                (b'bb2', abi),  # Do not drop the same carrier again.
                (b'bb3', abi),  # Not a cleanup exit.
                (b'bb4', None),  # A shared resume is not the ABI termination shape.
                (b'bb4', (b'drop(_4) -> [return: bb4, unwind terminate(cleanup)];',
                          b'goto -> bb4;'))):  # No independent cleanup drop.
            with self.subTest(target=target, edit=edit):
                graph = self.handle_graph(edit, normal_unwind=b'unwind: ' + target)
                self.assert_no_handle(graph)
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(reason='unsupported_or_unmatched_mir_paths')])

    def test_handle_rejects_unknown_mir_unwind_termination(self):
        for action in (b'unwind terminate(abi)', b'unwind terminate(cleanup)'):
            with self.subTest(action=action):
                graph = self.handle_graph((action, b'unwind terminate(unknown)'))
                self.assert_no_handle(graph)
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(reason='unsupported_or_unmatched_mir_paths')])

    def test_handle_rejects_early_nonblock_unwind_even_with_cleanup_elsewhere(self):
        for action in (b'terminate(abi)', b'continue'):
            with self.subTest(action=action):
                extra = (b'drop(_2) -> [return: bb5, unwind ' + action + b'];\n'
                         b'    }\n    bb5: {\n        drop(_1) ->')
                graph = self.handle_graph((b'drop(_1) ->', extra))
                self.assert_no_handle(graph)
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(reason='unsupported_or_unmatched_mir_paths')])

    def test_handle_environment_guard_is_distinct_from_carrier(self):
        original = (b'    bb0: {\n        _4 = RuntimeHandle { handle: copy _3 };\n'
                    b'        drop(_1) ->')
        guarded = (b'    let _5: Guard;\n    bb0: {\n'
                   b'        _4 = RuntimeHandle { handle: copy _3 };\n'
                   b'        _5 = Guard { env: copy _1 };\n        drop(_5) ->')
        graph = self.handle_graph((original, guarded))
        summarize(graph)
        flow = graph['jni_handle_flow']
        self.assertEqual(flow['unresolved'], [])
        self.assertEqual(len(flow['candidates']), 1)
        mir = flow['candidates'][0]['mir']
        self.assertEqual(mir['carrier'], '_4')
        self.assertEqual(mir['paths']['unwind']['unwind_from_line'], 13)
        self.assertEqual(mir['paths']['unwind']['drop_line'], 19)
        for old, new in ((b'env: copy _1', b'env: copy _3'),
                         (b'_5 = Guard', b'_4 = Guard'),
                         (b'let _5: Guard;', b'let _5: i64;'),
                         (b'let _5: Guard;', b'let _99: Guard;'),
                         (b'let _5: Guard;', b''),
                         (b'let _5: Guard;', b'let _5: Guard;\n    let _5: Guard;'),
                         (b'drop(_5)', b'drop(_2)')):
            with self.subTest(old=old, new=new):
                self.assert_no_handle(self.handle_graph((original, guarded.replace(old, new))))

    def test_handle_requires_unique_matching_carrier_declaration(self):
        declaration = b'let mut _4: RuntimeHandle;'
        for replacement in (b'', b'let mut _4: i64;', b'let mut _99: RuntimeHandle;',
                            declaration + b'\n    let _4: RuntimeHandle;',
                            declaration + b'\n    let _4: i64;'):
            with self.subTest(replacement=replacement):
                graph = self.handle_graph((declaration, replacement))
                self.assert_no_handle(graph)
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(reason='unsupported_or_unmatched_mir_paths')])

    def test_handle_requires_direct_immutable_local_and_resolved_calls(self):
        for case in ('write', 'other_local', 'other_argument', 'indirect', 'other_owner',
                     'same_name', 'recursive', 'nested', 'suspend', 'suspend_call',
                     'unresolved', 'ambiguous', 'missing_mir', 'duplicate_link', 'branch'):
            with self.subTest(case=case):
                graph = self.handle_graph()
                data = graph['kotlin']
                calls = data['calls']
                events = data['ir_events']
                if case == 'write':
                    events.append(dict(kind='write', path='Use.kt', start=52, operands=['12']))
                elif case == 'other_local':
                    events[-1]['operands'] = ['13']
                elif case == 'other_argument':
                    calls[1]['argument_offsets'][1] = 83
                elif case == 'indirect':
                    events[:] = [e for e in events if e['kind'] != 'local_argument']
                elif case == 'other_owner':
                    data['functions'][2]['jvm_owner'] = 'other/NativeBridge'
                elif case == 'same_name':
                    data['functions'].append(dict(data['functions'][0], path='Other.kt'))
                    calls[1]['caller'] = 3
                elif case == 'recursive':
                    calls.append(dict(calls[0], offset=55, candidates=[0]))
                elif case == 'nested':
                    calls[1]['nested'] = True
                elif case == 'suspend':
                    events.append(dict(kind='suspend', path='Use.kt', start=55, operands=[]))
                elif case == 'suspend_call':
                    calls[1]['suspend'] = True
                elif case == 'unresolved':
                    calls[1].update(resolution='lexical_candidate')
                elif case == 'ambiguous':
                    calls[1].update(candidates=[2, 1], candidate_count=2)
                elif case == 'missing_mir':
                    del graph['mir']['by_rust_index']['1']
                elif case == 'duplicate_link':
                    graph['jni_candidates'].append(dict(graph['jni_candidates'][1]))
                elif case == 'branch':
                    events.append(dict(kind='branch', path='Use.kt', start=51,
                                       operands=['52', '60']))
                self.assert_no_handle(graph)

    def test_handle_rejects_unmatched_calls_from_ir_input(self):
        for row in (
                ('call', 'Use.kt', 55, 60, 'Use.kt', 0, 'use', 'kotlin.Unit', 'false', ''),
                ('call', 'Use.kt', 55, 60, 'Use.kt', 0, 'missing', 'kotlin.Unit', 'false', ''),
                ('call', 'Use.kt', 70, 86, 'Other.kt', 0, 'nativeDestroy',
                 'kotlin.Int', 'false', '57,84'),
                ('unmatched_ir_call', 'Use.kt', 55, 60)):
            with self.subTest(row=row):
                graph = self.handle_graph(extra_rows=[row])
                self.assertEqual(len(graph['kotlin']['calls']), 2)
                self.assert_no_handle(graph)
                self.assertTrue(graph['kotlin_flow']['by_kotlin_index']['0']['unmatched_ir_call'])
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason='unmatched_ir_call')])

    def test_enclosing_ir_operator_preserves_exact_inner_call_but_vetoes_handle(self):
        owner = ('@owner', 0, 110)
        for call_end, boundary_end, boundary_owner, remaining in (
                (86, 100, owner, [1, 2]),
                (86, 86, owner, [1]),
                (86, 85, owner, [1]),
                (85, 100, owner, [1]),  # No exact syntax end.
                (86, 100, (), [1]),
                (86, 100, ('@owner', 2, 110), [1])):
            with self.subTest(call_end=call_end, boundary_end=boundary_end,
                              boundary_owner=boundary_owner):
                graph = self.handle_graph(create_tag=owner, destroy_tag=owner,
                    destroy_end=call_end, extra_rows=[
                        ('unmatched_ir_call', 'Use.kt', 70, boundary_end, *boundary_owner)])
                self.assert_no_handle(graph)
                self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], remaining)
                self.assertEqual(graph['kotlin']['calls'][1]['resolution'],
                                 'k2_ir_reference' if 2 in remaining else 'unresolved')
                self.assertTrue(graph['kotlin_flow']['by_kotlin_index']['0']['unmatched_ir_call'])
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason='unmatched_ir_call')])

    def test_k2_overload_inside_unmatched_plus_keeps_both_references(self):
        path = 'Check.kt'
        functions = [dict(path=path, name=name, start=start, offset=start + 4, end=end)
                     for name, start, end in (('which', 37, 71), ('which', 72, 116),
                                              ('check', 117, 161))]
        calls = [dict(caller=2, offset=start, syntax_end=end, resolution='ambiguous',
                      candidates=[0, 1], candidate_count=2)
                 for start, end in ((136, 144), (147, 161))]
        data = dict(functions=functions, calls=calls, sources={path: 'a'})
        owner = ('@owner', 117, 161)
        rows = [('file', path),
                ('unmatched_ir_call', path, 136, 161, *owner),
                ('call', path, 136, 144, *owner, path, 37, 'which', 'kotlin.Int', 'false', '142'),
                ('call', path, 147, 161, *owner, path, 72, 'which', 'kotlin.Int', 'false', '153')]
        kotlin_references(data, [b'\t'.join(base64.b64encode(str(x).encode()) for x in row)
                                 for row in rows])
        self.assertEqual([(c['resolution'], c['candidates']) for c in calls],
                         [('k2_ir_reference', [0]), ('k2_ir_reference', [1])])
        self.assertEqual([(e['kind'], e['start'], e['end']) for e in data['ir_events']],
                         [('unmatched_ir_call', 136, 161)])

    def test_unmatched_call_vetoes_only_the_conflicting_transfer(self):
        for start, end, remaining in ((70, 86, [1]), (70, 85, [1]),
                                      (30, 45, [2]), (55, 60, [1, 2]),
                                      (0, 110, [1, 2])):  # Positionless constructor anchored to caller.
            with self.subTest(start=start, end=end):
                graph = self.handle_graph(extra_rows=[
                    ('unmatched_ir_call', 'Use.kt', start, end)])
                self.assert_no_handle(graph)
                calls = graph['kotlin']['calls']
                for decl, call in enumerate(calls, 1):
                    if decl in remaining:
                        self.assertEqual(call['resolution'], 'k2_ir_reference')
                        self.assertEqual(call['candidates'], [decl])
                    else:
                        self.assertEqual(call['resolution'], 'unresolved')
                        self.assertEqual(call['candidates'], [])
                        self.assertNotIn('argument_offsets', call)
                self.assertEqual([(r['kotlin'], r['argument_to_rust'])
                                  for r in graph['jni_flow_candidates']],
                                 [(i, [[43 if i == 1 else 84, 2]]) for i in remaining])
                self.assertTrue(graph['kotlin_flow']['by_kotlin_index']['0']['unmatched_ir_call'])

    def test_rejected_creation_keeps_caller_diagnostic_beside_valid_path(self):
        for reject_destroy in (False, True):
            with self.subTest(reject_destroy=reject_destroy):
                rows = [('unmatched_ir_call', 'Use.kt', 30, 45)]
                if reject_destroy:
                    rows.append(('unmatched_ir_call', 'Use.kt', 70, 86))
                graph = self.handle_graph(with_valid_caller=True, extra_rows=rows)
                summarize(graph)
                flow = graph['jni_handle_flow']
                self.assertEqual(flow['unresolved'],
                                 [dict(caller=0, reason='unmatched_ir_call')])
                self.assertEqual([(r['caller'], r['path']) for r in flow['candidates']],
                                 [(3, 'Other.kt')])
                self.assertEqual([(r['caller'], r['kotlin']) for r in graph['jni_flow_candidates']],
                                 ([] if reject_destroy else [(0, 2)]) + [(3, 1), (3, 2)])
                self.assertEqual(graph['kotlin']['calls'][0]['candidates'], [])

    def test_handle_requires_matching_ir_owners_for_calls_and_local(self):
        owner = ('@owner', 0, 110)
        graph = self.handle_graph(create_tag=owner, destroy_tag=owner)
        summarize(graph)
        self.assertEqual([c['owner_span'] for c in graph['kotlin']['calls']],
                         [[0, 110], [0, 110]])
        self.assertEqual(graph['jni_handle_flow']['unresolved'], [])
        self.assertEqual([r['caller'] for r in graph['jni_handle_flow']['candidates']], [0])

        # Both sites can fit inside the syntax caller while executing in
        # different IR functions. The local_argument owner remains offset 0.
        different_start = ('@owner', 2, 110)
        shorter = ('@owner', 0, 100)
        for create, destroy in (
                (owner, ('@owner', 50, 100)),
                (('@owner', 12, 45), owner),
                (different_start, different_start),
                (shorter, shorter),
                (owner, ()), ((), owner)):
            with self.subTest(create=create, destroy=destroy):
                graph = self.handle_graph(create_tag=create, destroy_tag=destroy)
                calls = graph['kotlin']['calls']
                self.assertEqual([c['resolution'] for c in calls], ['k2_ir_reference'] * 2)
                self.assertEqual([c.get('owner_span') for c in calls],
                                 [list(tag[1:]) if tag else None for tag in (create, destroy)])
                self.assert_no_handle(graph)
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason='mismatched_ir_owner')])
                self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [1, 2])

    def test_initializer_diagnostics_veto_only_the_affected_handle_join(self):
        for detail, reason in (('initializer_reentry', 'incomplete_control'),
                               ('initializer_unresolved', 'initializer_unresolved'),
                               ('initializer_search_limit', 'initializer_search_limit')):
            with self.subTest(detail=detail):
                graph = self.handle_graph(with_valid_caller=True, extra_rows=[
                    ('incomplete_control', 'Use.kt', 17, 29, '@owner', 0, 110, detail)])
                summarize(graph)
                event = next(e for e in graph['kotlin']['ir_events']
                             if e['kind'] == 'incomplete_control')
                self.assertEqual(event['initializer_reason'], detail)
                self.assertEqual(event['operands'], [])
                summaries = graph['kotlin_flow']['by_kotlin_index']
                self.assertTrue(summaries['0']['incomplete_control'])
                self.assertEqual(summaries['0']['initializer_boundaries'], [[17, detail]])
                self.assertNotIn('initializer_boundaries', summaries['3'])
                self.assertEqual([(r['caller'], r['kotlin'])
                                  for r in graph['jni_flow_candidates']],
                                 [(0, 1), (0, 2), (3, 1), (3, 2)])
                flow = graph['jni_handle_flow']
                self.assertEqual(flow['unresolved'], [dict(caller=0, reason=reason)])
                self.assertEqual([(r['caller'], r['path']) for r in flow['candidates']],
                                 [(3, 'Other.kt')])

    def test_independent_object_boundary_rejects_only_its_handle_caller(self):
        graph = self.handle_graph(with_valid_caller=True, extra_rows=[
            ('incomplete_control', 'Use.kt', 46, 56, '@owner', 0, 110)])
        summarize(graph)
        flow = graph['jni_handle_flow']
        self.assertEqual(flow['unresolved'], [dict(caller=0, reason='incomplete_control')])
        self.assertEqual([(r['caller'], r['path']) for r in flow['candidates']],
                         [(3, 'Other.kt')])
        self.assertEqual([(r['caller'], r['kotlin']) for r in graph['jni_flow_candidates']],
                         [(0, 1), (0, 2), (3, 1), (3, 2)])

    def test_nested_boundary_uses_actual_ir_function_not_borrowed_span(self):
        for kind, operands, reason in (
                ('unmatched_ir_call', (), 'unmatched_ir_call'),
                ('call', ('Use.kt', 0, 'use', 'kotlin.Unit', 'false', ''), 'unmatched_ir_call'),
                ('throw', (), 'incomplete_control'),
                ('suspend', (), 'incomplete_control'),
                ('incomplete_control', (), 'incomplete_control'),
                ('branch', (50, 52), 'incomplete_control')):
            with self.subTest(kind=kind):
                graph = self.handle_graph(extra_rows=[
                    (kind, 'Use.kt', 46, 56, '@owner', 0, 110, *operands)])
                graph['kotlin']['functions'].append(dict(name='inner', path='Use.kt',
                                                          start=46, offset=49, end=56))
                self.assert_no_handle(graph)
                summaries = graph['kotlin_flow']['by_kotlin_index']
                self.assertTrue(summaries['0'][reason])
                inner = summaries.get('3', {})
                self.assertNotIn(reason, inner)
                specific_gap = {'throw': 'kotlin_exception_flow_not_resolved',
                                'suspend': 'kotlin_resume_flow_not_collected'}.get(kind)
                if specific_gap:
                    self.assertEqual(summaries['0']['exits'], [[kind, 0]])
                    self.assertEqual(summaries['0']['control'], [])
                    self.assertEqual(inner.get('exits', []), [])
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason=specific_gap or reason)])
                self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [1, 2])
        # Real boundaries of the local function must not veto the outer caller.
        graph = self.handle_graph(extra_rows=[
            ('unmatched_ir_call', 'Use.kt', 50, 52, '@owner', 46, 56),
            ('throw', 'Use.kt', 50, 52, '@owner', 46, 56),
            ('suspend', 'Use.kt', 52, 54, '@owner', 46, 56)])
        graph['kotlin']['functions'].append(dict(name='inner', path='Use.kt',
                                                  start=46, offset=49, end=56))
        summarize(graph)
        summaries = graph['kotlin_flow']['by_kotlin_index']
        self.assertTrue(summaries['3']['unmatched_ir_call'])
        self.assertNotIn('unmatched_ir_call', summaries['0'])
        self.assertEqual(summaries['3']['exits'], [['throw', 50], ['suspend', 52]])
        self.assertEqual(summaries['0']['exits'], [])
        self.assertEqual(graph['jni_handle_flow']['unresolved'], [])
        self.assertEqual([r['caller'] for r in graph['jni_handle_flow']['candidates']], [0])

    def test_foreign_boundary_does_not_replace_nested_syntax_call(self):
        for row in (('unmatched_ir_call', 'Use.kt', 30, 45, '@owner', 0, 120),
                    ('call', 'Use.kt', 30, 45, '@owner', 0, 120,
                     'Use.kt', 2, 'use', 'kotlin.Unit', 'false', '')):
            with self.subTest(kind=row[0]):
                graph = self.handle_graph(caller_start=2, extra_rows=[row])
                graph['kotlin']['functions'].append(dict(name='outer', path='Use.kt',
                                                          start=0, offset=1, end=120))
                summarize(graph)
                summaries = graph['kotlin_flow']['by_kotlin_index']
                self.assertTrue(summaries['3']['unmatched_ir_call'])
                self.assertNotIn('unmatched_ir_call', summaries['0'])
                self.assertEqual(graph['kotlin']['calls'][0]['candidates'], [1])
                self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [1, 2])
                self.assertEqual([r['caller'] for r in graph['jni_handle_flow']['candidates']], [0])

    def test_positionless_call_collisions_retain_each_caller_anchor(self):
        for ends in ((150, 55), (55, 150)):
            with self.subTest(ends=ends):
                graph = self.handle_graph(extra_rows=[
                    ('call', 'Use.kt', -1, end, 'Use.kt', 0, 'missing',
                     'kotlin.Unit', 'false', '') for end in ends])
                graph['kotlin']['functions'].append(dict(name='other', path='Use.kt',
                                                          start=120, offset=124, end=180))
                self.assert_no_handle(graph)
                self.assertEqual([e['end'] for e in graph['kotlin']['ir_events']
                                  if e['kind'] == 'unmatched_ir_call' and e['start'] == -1],
                                 [55, 150])
                flow = graph['kotlin_flow']
                self.assertEqual(flow['unmapped_events'], 2)
                for caller in ('0', '3'):
                    self.assertTrue(flow['by_kotlin_index'][caller]['unmapped_ir_event'])
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason='unmapped_ir_event')])
                self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [1, 2])

    def test_captured_write_is_matched_by_definition_and_path(self):
        for path, target, rejected in (('Use.kt', 12, True),
                                       ('Use.kt', 50, False),
                                       ('NativeBridge.kt', 12, False)):
            with self.subTest(path=path, target=target):
                graph = self.handle_graph(extra_rows=[
                    ('define', 'Use.kt', 50, 52, 51),
                    ('write', path, 52, 54, target)])
                graph['kotlin']['functions'].append(dict(name='inner', path='Use.kt',
                                                          start=46, offset=49, end=56))
                summarize(graph)
                summaries = graph['kotlin_flow']['by_kotlin_index']
                if path == 'Use.kt':
                    self.assertIn(['write', 52, target], summaries['3']['data'])
                self.assertNotIn(['write', 52, target], summaries['0']['data'])
                flow = graph['jni_handle_flow']
                if rejected:
                    self.assertEqual(flow['candidates'], [])
                    self.assertEqual(flow['unresolved'], [dict(
                        caller=0, reason='ambiguous_or_modified_definition')])
                else:
                    self.assertEqual(flow['unresolved'], [])
                    self.assertEqual([r['definition_offset'] for r in flow['candidates']], [12])

    def test_unmapped_events_cannot_hide_handle_writes_or_calls(self):
        for row in (('write', 'Use.kt', -1, 55, 12),
                    ('write', 'Use.kt', -1, -1, 12),
                    ('unmatched_ir_call', 'Use.kt', -1, 55),
                    ('unmatched_ir_call', 'Use.kt', -1, -1)):
            with self.subTest(row=row):
                graph = self.handle_graph(extra_rows=[row])
                self.assert_no_handle(graph)
                flow = graph['kotlin_flow']
                self.assertEqual(flow['unmapped_events'], 1)
                self.assertTrue(flow['by_kotlin_index']['0']['unmapped_ir_event'])
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason='unmapped_ir_event')])

    def test_empty_unscoped_boundary_cannot_hide_a_call_or_exit(self):
        for kind in ('unmatched_ir_call', 'incomplete_control', 'return', 'throw'):
            with self.subTest(kind=kind):
                graph = self.handle_graph(caller_start=2, extra_rows=[(kind, 'Use.kt', 0, 0)])
                self.assert_no_handle(graph)
                flow = graph['kotlin_flow']
                self.assertEqual(flow['unmapped_events'], 1)
                self.assertTrue(flow['by_kotlin_index']['0']['unmapped_ir_event'])
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason='unmapped_ir_event')])
                self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [1, 2])

    def test_unmapped_events_in_other_scopes_preserve_handle(self):
        graph = self.handle_graph(extra_rows=[
            ('write', 'Use.kt', -1, -1, 132),
            ('unmatched_ir_call', 'Use.kt', -1, 150),
            ('unmatched_ir_call', 'NativeBridge.kt', -1, -1)])
        graph['kotlin']['functions'].append(dict(name='other', path='Use.kt',
                                                  start=120, offset=124, end=180))
        summarize(graph)
        flow = graph['kotlin_flow']
        self.assertEqual(flow['unmapped_events'], 3)
        self.assertTrue(flow['by_kotlin_index']['3']['unmapped_ir_event'])
        self.assertNotIn('unmapped_ir_event', flow['by_kotlin_index']['0'])
        self.assertEqual(graph['jni_handle_flow']['unresolved'], [])
        self.assertEqual([r['caller'] for r in graph['jni_handle_flow']['candidates']], [0])

    def test_unmatched_ir_call_is_scoped_to_its_caller(self):
        graph = self.handle_graph(extra_rows=[
            ('call', 'Use.kt', 145, 150, 'Use.kt', 0, 'use', 'kotlin.Unit', 'false', '')])
        graph['kotlin']['functions'].append(dict(name='other', path='Use.kt',
                                                  start=120, offset=124, end=180))
        summarize(graph)
        summaries = graph['kotlin_flow']['by_kotlin_index']
        self.assertTrue(summaries['3']['unmatched_ir_call'])
        self.assertNotIn('unmatched_ir_call', summaries['0'])
        self.assertEqual([r['caller'] for r in graph['jni_handle_flow']['candidates']], [0])

    def test_handle_rejects_incomplete_control_from_ir_input(self):
        for kind, operands in (
                ('branch', (52, -1)), ('loop', (-1, 60)),
                ('try', (-1, 70, '60')), ('try', (52, -1, '')),
                ('try', (52, -1, '-1')), ('incomplete_control', ())):
            with self.subTest(kind=kind, operands=operands):
                graph = self.handle_graph(extra_rows=[(kind, 'Use.kt', 51, 65, *operands)])
                self.assert_no_handle(graph)
                summary = graph['kotlin_flow']['by_kotlin_index']['0']
                self.assertTrue(summary['incomplete_control'])
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(caller=0, reason='incomplete_control')])
                if kind == 'try' and operands[0] == -1:
                    self.assertEqual(summary['control'], [])
                    self.assertEqual(summary['unlocated_exception_boundaries'], [51])

    def test_scope_anchored_incomplete_control_blocks_only_its_caller(self):
        for start, end, rejected in ((0, 110, True), (120, 180, False)):
            with self.subTest(start=start, end=end):
                graph = self.handle_graph(extra_rows=[
                    ('incomplete_control', 'Use.kt', start, end)])
                graph['kotlin']['functions'].append(dict(name='other', path='Use.kt',
                                                          start=120, offset=124, end=180))
                summarize(graph)
                summaries = graph['kotlin_flow']['by_kotlin_index']
                self.assertTrue(summaries['0' if rejected else '3']['incomplete_control'])
                self.assertEqual([r['kotlin'] for r in graph['jni_flow_candidates']], [1, 2])
                flow = graph['jni_handle_flow']
                if rejected:
                    self.assertEqual(flow['candidates'], [])
                    self.assertEqual(flow['unresolved'],
                                     [dict(caller=0, reason='incomplete_control')])
                else:
                    self.assertNotIn('incomplete_control', summaries['0'])
                    self.assertEqual(flow['unresolved'], [])
                    self.assertEqual([r['caller'] for r in flow['candidates']], [0])

    def test_handle_mir_accepts_qualified_value_types_and_lifetimes(self):
        graph = self.handle_graph((
            b'_2: JClass, _3: i64',
            b"_2: jni::objects::JClass<'_>, _3: std::primitive::i64"))
        summarize(graph)
        self.assertEqual(graph['jni_handle_flow']['unresolved'], [])
        self.assertEqual(len(graph['jni_handle_flow']['candidates']), 1)
        self.assertEqual(graph['mir']['by_rust_index']['1']['jni_types'],
                         ['EnvUnowned', 'JClass', 'i64', 'i32'])

    def test_handle_mir_accepts_supported_jni_wrapper_paths(self):
        graph = self.handle_graph((
            b'_1: EnvUnowned, _2: JClass, _3: JString',
            b"_1: ::jni::EnvUnowned<'a>, _2: jni::objects::JClass<'a>, "
            b"_3: jni::objects::JString<'a>"))
        summarize(graph)
        self.assertEqual(graph['mir']['by_rust_index']['0']['jni_types'],
                         ['EnvUnowned', 'JClass', 'JString', 'i64'])
        self.assertEqual(graph['jni_handle_flow']['unresolved'], [])
        self.assertEqual(len(graph['jni_handle_flow']['candidates']), 1)

    def test_handle_mir_rejects_unrelated_same_named_wrappers(self):
        for old, new in (
                (b'_1: EnvUnowned', b'_1: unrelated::EnvUnowned'),
                (b'_2: JClass, _3: i64', b'_2: unrelated::JClass, _3: i64'),
                (b'_3: JString', b"_3: unrelated::JString<'a>"),
                (b'_2: JClass', b'_2: unrelated::jni::objects::JClass'),
                (b'_3: JString', b'_3: ::unrelated::objects::JString')):
            with self.subTest(old=old, new=new):
                graph = self.handle_graph((old, new))
                self.assert_no_handle(graph)
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(reason='unsupported_or_unmatched_mir_paths')])

    def test_handle_mir_rejects_non_value_and_unsupported_types(self):
        for old, new in (
                (b'_3: i64', b'_3: &std::primitive::i64'),
                (b'_3: i64', b'_3: &mut core::primitive::i64'),
                (b'_3: i64', b'_3: *const std::primitive::i64'),
                (b'_3: i64', b'_3: *mut core::primitive::i64'),
                (b'_3: i64', b"_3: std::primitive::i64<'a>"),
                (b'_3: i64', b'_3: other::i64'),
                (b'_3: JString', b"_3: &'a jni::objects::JString<'a>"),
                (b'_3: JString', b'_3: jni::objects::JString<Other>'),
                (b'_2: JClass', b'_2: *const jni::objects::JClass'),
                (b'_1: EnvUnowned', b'_1: &jni::EnvUnowned')):
            with self.subTest(old=old, new=new):
                graph = self.handle_graph((old, new))
                self.assert_no_handle(graph)
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(reason='unsupported_or_unmatched_mir_paths')])

    def test_handle_rejects_undefined_mir_drop_origin(self):
        for place in (b'_99', b'_5', b'_0', b'_3'):
            with self.subTest(place=place):
                graph = self.handle_graph((b'drop(_1)', b'drop(' + place + b')'))
                self.assert_no_handle(graph)
                self.assertEqual(graph['jni_handle_flow']['unresolved'],
                                 [dict(reason='unsupported_or_unmatched_mir_paths')])

    def test_handle_rejects_truncated_mir_even_after_exit(self):
        tail = b'resume;\n    }\n}\n'
        for old, new in ((tail, b'resume;'),
                         (tail, b'resume;\n    }\n'),
                         (tail, b'resume;\n}\n'),
                         (b'\n}\nfn bridge::', b'\nfn bridge::'),
                         (b'    }\n    bb1: {', b'    bb1: {')):
            with self.subTest(old=old, new=new):
                with self.assertRaisesRegex(ValueError, 'unterminated MIR'):
                    self.handle_graph((old, new))

    def test_handle_rejects_unrelated_or_incomplete_mir(self):
        for old, new in (
                (b'handle: copy _3', b'handle: copy _2'),
                (b'drop(_4) -> [return: bb3', b'drop(_5) -> [return: bb3'),
                (b'drop(_4) -> [return: bb4', b'drop(_5) -> [return: bb4'),
                (b'drop(_4) -> [return: bb4', b'_4 = copy _5;\n        drop(_4) -> [return: bb4'),
                (b'drop(_1) ->', b'_5 = recursive(copy _3) ->'),
                (b'return: bb3', b'return: bb1'),
                (b'unwind: bb2', b'unwind continue'),
                (b'drop(_4) -> [return: bb4, unwind terminate(cleanup)];',
                 b'terminate(abi);'),
                (b'_0 = const 0_i32;\n        return;', b'terminate(abi);'),
                (b'const 17_i64', b'const 0_i64'),
                (b'const 17_i64', b'const -1_i64'),
                (b'const 17_i64', b'const 9223372036854775808_i64'),
                (b'const 17_i64', b'copy _99'),
                (b'const 17_i64', b'move _3'),
                (b'_3: i64', b'_3: i32')):
            with self.subTest(old=old, new=new):
                self.assert_no_handle(self.handle_graph((old, new)))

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
