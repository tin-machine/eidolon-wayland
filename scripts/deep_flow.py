"""Small compiler-backed summaries, not path feasibility or lifetime proofs."""
from collections import Counter, defaultdict


def kotlin(data, *, read_ends=None):
    by_path = defaultdict(list)
    for i, fn in enumerate(data['functions']):
        by_path[fn['path']].append((i, fn))
    summaries = {}
    unmapped = 0
    def enclosing(path, pos, end=None):
        possible = [(f['end'] - f['start'], i) for i, f in by_path[path]
                    if f['start'] <= pos < f['end'] and (end is None or end <= f['end'])]
        return min(possible)[1] if possible else None

    def summary_for(index):
        return summaries.setdefault(str(index), dict(control=[], data=[], exits=[]))

    def record_read_end(index, event):
        # Bounds can veto a transfer without establishing a def-use edge.
        if read_ends is not None and event['kind'] == 'read' and 'end' in event:
            read_ends[index, event['start']].append(event['end'])

    # Rejected observations outside the K2 file set carry no flow facts,
    # but an observed unmatched call still vetoes a complete caller summary.
    for call in data.get('calls', ()):
        if call.get('unmatched_ir_call'):
            summary_for(call['caller'])['unmatched_ir_call'] = True

    for event in data.get('ir_events', []):
        path, pos = event['path'], event['start']
        operands = event['operands']
        kind = event['kind']
        index = enclosing(path, pos)
        if 'owner_span' in event:
            owner = enclosing(path, *event['owner_span'])
            if owner is not None and owner != index:
                # The site's smallest syntax scope is not the executing IR
                # function. Veto its actual owner without inventing CFG edges.
                key = 'unmatched_ir_call' if kind == 'unmatched_ir_call' else 'incomplete_control'
                summary_for(owner)[key] = True
                if kind in ('throw', 'suspend'):
                    # The execution owner is known, but the borrowed site is
                    # not a reliable location for the exit. Anchor at the owner.
                    summary_for(owner)['exits'].append([kind, event['owner_span'][0]])
                elif kind == 'try':
                    # Retain the exception boundary, not edges from borrowed offsets.
                    summary_for(owner).setdefault('unlocated_exception_boundaries', []).append(
                        event['owner_span'][0])
                    summary_for(owner)['borrowed_exception_boundary'] = True
                # A borrowed syntax span must not hide a read by the IR owner.
                record_read_end(owner, event)
                if 'initializer_reason' in event:
                    summary_for(owner).setdefault('initializer_boundaries', []).append(
                        [pos, event['initializer_reason']])
                continue
        if index is None:
            unmapped += 1
            # End is exclusive. Other offsets can veto an incomplete join,
            # but cannot establish a data-flow edge without a start position.
            anchors = [event.get('end', -1) - 1]
            # The first local_argument operand is a slot, not an offset.
            fields = operands[1:] if kind == 'local_argument' else operands
            anchors.extend(int(x) for field in fields for x in str(field).split(',') if x)
            affected = {enclosing(path, x) for x in anchors if x >= 0}
            affected.discard(None)
            # Older observations can contain an empty boundary span such as 0..0
            # instead of the producer's enclosing declaration anchor.
            empty_boundary = (kind in ('unmatched_ir_call', 'incomplete_control', 'return',
                                       'throw', 'suspend', 'branch', 'loop', 'try')
                              and event.get('end', -1) <= pos)
            if not affected and (pos < 0 or empty_boundary):
                # No usable scope anchor: do not assume any caller in this file is complete.
                affected = {i for i, _ in by_path[path]}
            for i in sorted(affected):
                summary_for(i)['unmapped_ir_event'] = True
            continue
        summary = summary_for(index)
        if kind in ('unmatched_ir_call', 'incomplete_control'):
            summary[kind] = True
            if 'initializer_reason' in event:
                summary.setdefault('initializer_boundaries', []).append(
                    [pos, event['initializer_reason']])
            if 'rejected_target' in event:
                summary.setdefault('rejected_targets', []).append(event['rejected_target'])
        elif kind == 'local_argument':
            summary.setdefault('direct_arguments', []).append(
                [pos, event.get('end', -1), *map(int, operands)])
        elif kind in ('read', 'write', 'define'):
            record_read_end(index, event)
            operand = int(operands[0])
            if operand >= 0:
                source, target = (pos, operand) if kind == 'write' else (operand, pos)
                summary['data'].append([kind, source, target])
            else:
                summary['incomplete_data'] = True
        elif kind in ('branch', 'loop', 'try'):
            if kind == 'try':
                body, cleanup, catches = operands
                src = int(body)
                targets = [('exception', int(x)) for x in catches.split(',') if x]
                if int(cleanup) >= 0:
                    targets.append(('finally', int(cleanup)))
                if src < 0:
                    # A missing body position means the exception boundary
                    # cannot be anchored to a control-flow edge.
                    summary.setdefault('unlocated_exception_boundaries', []).append(pos)
            else:
                src, dest = map(int, operands)
                targets = [(kind, dest)]
            if not targets:
                summary['incomplete_control'] = True
            for edge, dest in targets:
                if min(src, dest) < 0:
                    summary['incomplete_control'] = True
                else:
                    summary['control'].append([edge, src, dest])
        else:
            summary['exits'].append([kind, pos])
    return dict(by_kotlin_index=summaries, unmapped_events=unmapped)


def _handle_paths(create, destroy, parameter):
    """One direct return and one single-field carrier; reject opaque or cyclic CFGs."""
    if (create.get('jni_types') != ['EnvUnowned', 'JClass', 'JString', 'i64']
            or destroy.get('jni_types') != ['EnvUnowned', 'JClass', 'i64', 'i32']):
        return None
    source = create['blocks']
    if len(source) != 1 or source[0]['id'] != 'bb0' or source[0]['cleanup']:
        return None
    result = source[0].get('jni_steps', [])
    if [s[0] for s in result] != ['result', 'return']:
        return None
    blocks = {b['id']: b for b in destroy['blocks']}
    entry = blocks.get('bb0', {}).get('jni_steps', [])
    if not entry or entry[0][0] != 'pack':
        return None
    _, pack_line, carrier, typename, field, origin = entry[0]
    # JNI argument numbers are zero-based; MIR reserves _0 for the return place.
    declared = destroy.get('jni_locals', {})
    if (origin != f'_{parameter + 1}' or int(carrier[1:]) <= parameter + 1
            or declared.get(carrier) != [typename]):
        return None
    entry = entry[1:]
    # The i64 handle itself is not a droppable resource. Only the two implicit
    # JNI inputs and explicitly initialized carriers are known in this profile.
    drop_places = {'_1', '_2', carrier}
    # The ABI fixture constructs a separate guard from the environment.
    # It must not overwrite or consume the handle carrier.
    if [s[0] for s in entry] == ['pack', 'drop']:
        (_, _, guard, guard_type, _, guard_origin), guard_drop = entry
        if (guard_origin != '_1' or guard == carrier or int(guard[1:]) <= parameter + 1
                or declared.get(guard) != [guard_type] or guard_drop[2] != guard):
            return None
        drop_places.add(guard)
        entry = [guard_drop]
    carrier_unwind = None
    pending = [('bb0', [], None, None)]
    seen = set()
    paths = {}
    while pending:
        key, path, failure, release = pending.pop()
        if key in seen or key not in blocks or len(seen) >= 32:
            return None
        seen.add(key)
        block = blocks[key]
        if block['cleanup'] != (failure is not None):
            return None
        path = path + [key]
        steps = entry if key == 'bb0' else block.get('jni_steps', [])
        kinds = [s[0] for s in steps]
        if kinds in (['status', 'return'], ['resume'], ['terminate(abi)']):
            route = 'normal' if failure is None else 'unwind'
            if (release is None or route in paths or block['successors']
                    or (kinds[-1] == 'return') != (failure is None)):
                return None
            paths[route] = dict(blocks=path, drop_line=release, exit_line=steps[-1][1],
                                exit=kinds[-1], unwind_from_line=failure)
            continue
        if kinds not in (['drop'], ['goto']) or not block['successors']:
            return None
        step = steps[0]
        if step[0] == 'drop' and step[2] not in drop_places:
            return None
        if step[0] == 'drop' and step[2] == carrier:
            if release is not None:
                return None
            release = step[1]
        unwind = block.get('unwind', '')
        if unwind.startswith('bb'):
            if failure is not None:
                return None
            if step[0] == 'drop' and step[2] == carrier:
                # This is not independent cleanup evidence. rustc can share
                # the ABI termination block with the guard's cleanup path.
                carrier_unwind = unwind
            elif release is not None:
                return None
            else:
                pending.append((unwind, path, step[1], None))
        elif unwind and release is None:
            # A non-block unwind before the carrier drop has no observed cleanup.
            return None
        pending.append((block['successors'][0], path, failure, release))
    if set(paths) != {'normal', 'unwind'} or seen != set(blocks):
        return None
    if carrier_unwind is not None:
        cleanup = paths['unwind']
        if cleanup['exit'] != 'terminate(abi)' or cleanup['blocks'][-1] != carrier_unwind:
            return None
        paths['normal']['drop_unwind_target'] = carrier_unwind
    return dict(create_header_line=create['header_line'], result_line=result[0][1],
                return_line=result[1][1], destroy_header_line=destroy['header_line'],
                parameter=parameter, input_place=origin, carrier=carrier, carrier_type=typename,
                field=field, pack_line=pack_line, paths=paths)


def _handle_flow(graph, invalid_ranges):
    """Join only the NativeBridge runtime handle, never arbitrary Long values."""
    owner = 'io/github/tinmachine/eidolon/NativeBridge'
    report = dict(profile='nativeCreate-nativeDestroy-v1', candidate_only=True,
                  candidates=[], unresolved=[])
    data = graph['kotlin']
    functions = data.get('functions', [])
    endpoints = []
    for name, descriptor in (('nativeCreate', '(Ljava/lang/String;)J'), ('nativeDestroy', '(J)I')):
        ids = [i for i, fn in enumerate(functions)
               if fn.get('jvm_owner') == owner and fn.get('name') == name]
        links = [link for link in graph['jni_candidates'] if link['kotlin'] in ids]
        if (len(ids) != 1 or len(links) != 1 or not functions[ids[0]].get('jvm_static')
                or links[0].get('javap_static') is not True
                or links[0].get('descriptor') != descriptor
                or links[0].get('resolution') != 'short_name_candidate'
                or links[0].get('rust_shape') != 'compatible_shape'
                or links[0].get('arguments') != [[0, 2]]
                or not links[0].get('return_candidate')
                or any(u['kotlin'] in ids for u in graph.get('jni_unresolved', []))):
            report['unresolved'].append(dict(endpoint=name, reason='missing_or_ambiguous_static_jni'))
            return report
        if functions[ids[0]].get('jni_name') in graph.get('mir', {}).get('ambiguous_jni_names', ()):
            report['unresolved'].append(dict(endpoint=name, reason='ambiguous_wrapper_identity'))
            return report
        endpoints.append(links[0])
    create, destroy = endpoints
    mir = graph.get('mir', {}).get('by_rust_index', {})
    bodies = [mir.get(str(link['rust'])) for link in endpoints]
    if not all(bodies):
        report['unresolved'].append(dict(reason='missing_wrapper_mir'))
        return report
    paths = _handle_paths(*bodies, destroy['arguments'][0][1])
    if not paths:
        report['unresolved'].append(dict(reason='unsupported_or_unmatched_mir_paths'))
        return report
    calls = defaultdict(list)
    for call in data['calls']:
        calls[call['caller']].append(call)
    transfers = defaultdict(list)
    for row in graph['jni_flow_candidates']:
        transfers[row['caller']].append(row)
    summaries = graph.get('kotlin_flow', {}).get('by_kotlin_index', {})
    # Keep the general def-use triples unchanged. Check the complete spans
    # of the unique definition and read when joining the handle.
    span_ends = {(e['path'], e['kind'], e['start']): e.get('end', -1)
                 for e in data.get('ir_events', []) if e['kind'] in ('define', 'read')}
    # A captured local can be written from a different, nested IR scope.
    write_targets = {(e['path'], int(e['operands'][0]))
                     for e in data.get('ir_events', []) if e['kind'] == 'write'}
    for caller in calls:
        rows = transfers.get(caller, [])
        # Preserve the creation diagnostic without publishing a rejected transfer.
        invalid = invalid_ranges.get((caller, create['kotlin']))
        bounds = invalid_ranges.get((caller, destroy['kotlin']))
        if 'suspend_jni_callee' in (invalid, bounds):
            report['unresolved'].append(dict(caller=caller, reason='suspend_jni_callee'))
            continue
        if invalid:
            reason = {'missing_argument_offset': 'missing_creation_argument_offset',
                      'argument_count_mismatch': 'creation_argument_count_mismatch'}.get(
                          invalid, 'invalid_creation_range')
            report['unresolved'].append(dict(caller=caller, reason=reason))
            continue
        fn = functions[caller]
        summary = summaries.get(str(caller), {})
        has_creation = any(row['kotlin'] == create['kotlin'] for row in rows)
        # A rejected creation still identifies an attempted join, even if
        # another caller has a complete path or both transfers were withheld.
        if (not has_creation and create['kotlin'] not in summary.get('rejected_targets', ())
                and not any(row['kotlin'] == destroy['kotlin'] for row in rows)
                and bounds is None):
            continue
        # IR's suspend observation has no continuation-state/value mapping.
        # Likewise the try edges describe structure, not which throw reaches
        # a handler or whether its finally reaches the JNI call. Neither is
        # evidence for connecting a Kotlin exit to Rust's unwind path.
        exit_kinds = {kind for kind, _ in summary.get('exits', ())}
        resume_gap = 'suspend' in exit_kinds
        # A missing try body alone retains the existing incomplete_control
        # diagnostic. With suspension, report its exception gap as well.
        exception_gap = ('throw' in exit_kinds or summary.get('borrowed_exception_boundary')
                         or (resume_gap and bool(summary.get('unlocated_exception_boundaries')))
                         or any(kind in ('exception', 'finally')
                                for kind, _, _ in summary.get('control', ())))
        if resume_gap:
            report['unresolved'].append(dict(caller=caller, reason='kotlin_resume_flow_not_collected'))
        if exception_gap:
            report['unresolved'].append(dict(caller=caller, reason='kotlin_exception_flow_not_resolved'))
        if resume_gap or exception_gap:
            continue
        missing = next((key for key in ('unmatched_ir_call', 'incomplete_control',
                                        'unmapped_ir_event') if summary.get(key)), None)
        if missing == 'incomplete_control':
            # Preserve the existing reentry veto, but distinguish an opaque or
            # truncated initializer search from an observed path to the caller.
            missing = next((reason for _, reason in summary.get('initializer_boundaries', ())
                            if reason in ('initializer_unresolved', 'initializer_search_limit')),
                           missing)
        if missing:
            report['unresolved'].append(dict(caller=caller, reason=missing))
            continue
        if not has_creation:
            report['unresolved'].append(dict(caller=caller, reason='missing_resolved_k2_creation'))
            continue
        # Preserve the handle diagnostics when an out-of-scope transfer was withheld.
        if bounds in ('before_caller', 'after_caller', 'after_syntax', 'invalid_argument_read'):
            reason = ('invalid_creation_range' if bounds == 'before_caller'
                      else 'missing_same_local_argument')
            report['unresolved'].append(dict(caller=caller, reason=reason))
            continue
        rows = sorted(rows, key=lambda row: row['call_offset'])
        if (len(calls[caller]) != 2 or caller in (create['kotlin'], destroy['kotlin'])
                or [r['kotlin'] for r in rows] != [create['kotlin'], destroy['kotlin']]
                or any(c.get('nested') or c.get('suspend') is not False for c in calls[caller])
                or fn.get('partial_file') or fn.get('suspend') or not summary
                or summary.get('incomplete_data') or summary['control'] or summary['exits']):
            report['unresolved'].append(dict(caller=caller, reason='non_direct_or_incomplete_caller'))
            continue
        first, last = rows
        create_at, destroy_at = first['call_offset'], last['call_offset']
        destroy_end = last.get('call_end', -1)
        arg, parameter = last['argument_to_rust'][0]
        definitions = [(src, dst) for kind, src, dst in summary['data'] if kind == 'define']
        if (len(definitions) != 1 or definitions[0][0] != create_at
                or (fn['path'], definitions[0][1]) in write_targets
                or first['result_type'] != 'kotlin.Long' or last['result_type'] != 'kotlin.Int'
                or parameter != paths['parameter']):
            report['unresolved'].append(dict(caller=caller, reason='ambiguous_or_modified_definition'))
            continue
        local = definitions[0][1]
        create_call, destroy_call = sorted(calls[caller], key=lambda c: c['offset'])
        receiver, config = create_call['argument_offsets']
        create_end = first.get('call_end', -1)
        define_end = span_ends.get((fn['path'], 'define', local), -1)
        # The object receiver can precede the selector's IR start. The entire
        # initializer must fit inside the definition, before the destroy receiver.
        if not (fn['start'] <= local < receiver <= create_at < config < create_end
                <= define_end <= destroy_call['argument_offsets'][0] <= destroy_at):
            report['unresolved'].append(dict(caller=caller, reason='invalid_creation_range'))
            continue
        reads = [(src, dst) for kind, src, dst in summary['data']
                 if kind == 'read' and (src == local or dst == arg)]
        direct = [r for r in summary.get('direct_arguments', []) if r[0] == destroy_at]
        read_end = span_ends.get((fn['path'], 'read', arg), -1)
        if (reads != [(local, arg)]
                or not destroy_at < arg < read_end <= destroy_end <= fn['end']
                or read_end > destroy_call.get('syntax_end', destroy_end)
                or len(direct) != 1 or len(direct[0]) != 7
                or direct[0][:6] != [destroy_at, destroy_end, 1, arg, local, create_at]
                or not fn['start'] <= direct[0][6] <= fn['offset']):
            report['unresolved'].append(dict(caller=caller, reason='missing_same_local_argument'))
            continue
        # Containment alone does not identify the executing function: a
        # nested IR function may occupy part of the same syntax caller.
        # Preserve legacy observations only when neither call has a tag.
        if 'owner_span' in create_call or 'owner_span' in destroy_call:
            expected_owner = [direct[0][6], fn['end']]
            if (create_call.get('owner_span') != expected_owner
                    or destroy_call.get('owner_span') != expected_owner):
                report['unresolved'].append(dict(caller=caller, reason='mismatched_ir_owner'))
                continue
        report['candidates'].append(dict(caller=caller, path=fn['path'],
            create_kotlin=create['kotlin'], destroy_kotlin=destroy['kotlin'],
            create_rust=create['rust'], destroy_rust=destroy['rust'],
            definition_offset=local, create_call_offset=create_at, destroy_call_offset=destroy_at,
            read_offset=arg, mir=paths, candidate_only=True))
    if not report['candidates'] and not report['unresolved']:
        report['unresolved'].append(dict(reason='missing_resolved_k2_creation'))
    return report


def _direct_argument_spans(graph, read_ends):
    """Collect known read bounds for argument vetoes, not local identity proofs."""
    sites = defaultdict(list)
    summaries = graph.get('kotlin_flow', {}).get('by_kotlin_index', {})
    for index, summary in summaries.items():
        for row in summary.get('direct_arguments', ()):
            if len(row) < 5:
                continue
            site, _, slot, start, local = row[:5]
            caller = int(index)
            path = graph['kotlin']['functions'][caller]['path']
            sites[path, start, local].append((caller, site, slot))
    spans = defaultdict(set)
    for event in graph['kotlin'].get('ir_events', ()):
        if event['kind'] != 'read' or 'end' not in event:
            continue
        start = event['start']
        key = (event['path'], start, int(event['operands'][0]))
        # Keep every matching end so a duplicate cannot hide an overrun.
        for caller, site, slot in sites.get(key, ()):
            spans[caller, site].add((slot, start, event['end']))
    # A missing local_argument must not hide an invalid read. The caller
    # index also scopes the file. Only a unique explicit slot can use this
    # positional fallback; it never supplies a missing direct_arguments row.
    slots = {}
    for call in graph['kotlin']['calls']:
        for slot, start in enumerate(call.get('argument_offsets', ())[1:], 1):
            key = (call['caller'], start)
            if key in read_ends:
                slots[key] = None if key in slots else (call['offset'], slot)
    for key, match in slots.items():
        if match is not None:
            caller, start = key
            site, slot = match
            spans[caller, site].update((slot, start, stop) for stop in read_ends[key])
    return spans


def summarize(graph):
    read_ends = defaultdict(list)
    if 'ir_events' in graph['kotlin']:
        graph['kotlin_flow'] = kotlin(graph['kotlin'], read_ends=read_ends)
    for key, mir in graph.get('mir', {}).get('by_rust_index', {}).items():
        blocks = mir['blocks']
        summary = dict(events=dict(Counter(event[0] for b in blocks for event in b['events'])),
                       cleanup_blocks=sum(b['cleanup'] for b in blocks),
                       unwind_edges=sum('unwind' in b for b in blocks))
        graph['rust']['functions'][int(key)]['mir_candidate'] = summary
    # Connect K2 argument positions to JVM slots and the two implicit JNI parameters.
    # Only the direct @JvmStatic shape is supported here.
    links = defaultdict(list)
    for link in graph['jni_candidates']:
        if link.get('rust_shape') == 'compatible_shape':
            links[link['kotlin']].append(link)
    transfers = []
    invalid_ranges = {}
    direct_spans = _direct_argument_spans(graph, read_ends)
    for call in graph['kotlin']['calls']:
        if (call['resolution'] != 'k2_ir_reference' or len(call.get('candidates', [])) != 1
                or call.get('candidate_count', 1) != 1):
            continue
        decl = call['candidates'][0]
        if len(links[decl]) != 1 or not graph['kotlin']['functions'][decl].get('jvm_static'):
            continue
        link = links[decl][0]
        if link.get('javap_static') is False:
            continue
        key = (call['caller'], decl)
        # A suspend callee is incompatible with this direct static JVM shape.
        # A separate suspend boundary in the caller only vetoes the handle join.
        if call.get('suspend') is True:
            invalid_ranges[key] = 'suspend_jni_callee'
            continue
        args = call['argument_offsets']
        if len(args) != len(link['arguments']) + 1:
            invalid_ranges[key] = 'argument_count_mismatch'
            continue
        if any(x < 0 for x in args):
            invalid_ranges[key] = 'missing_argument_offset'
            continue
        # The object receiver may precede the selector. Explicit arguments
        # must start strictly after it and inside the observed call span.
        fn = graph['kotlin']['functions'][call['caller']]
        offset = call['offset']
        caller_end = fn.get('end')
        # Older observations without ir_end still have the caller's exclusive bound.
        end = call.get('ir_end', caller_end)
        last_start = max(offset, *args)
        if (args[0] > offset or any(x <= offset for x in args[1:])
                or (end is not None and last_start >= end)):
            invalid_ranges[key] = 'invalid_call'
            continue
        if args[0] < fn.get('start', 0):
            invalid_ranges[key] = 'before_caller'
            continue
        if caller_end is not None and end > caller_end:
            invalid_ranges[key] = 'after_caller'
            continue
        # A direct IR call may extend past the syntax expression. Preserve
        # its original end, but never take argument offsets from that suffix.
        syntax_end = call.get('syntax_end')
        if syntax_end is not None and last_start >= syntax_end:
            invalid_ranges[key] = 'after_syntax'
            continue
        # A known direct read must fit completely inside both call spans.
        # Slot zero is the receiver, not an explicit JNI argument.
        if any(0 < slot < len(args) and args[slot] == start
               and (stop <= start or (end is not None and stop > end)
                    or (syntax_end is not None and stop > syntax_end))
               for slot, start, stop in direct_spans.get((call['caller'], offset), ())):
            invalid_ranges[key] = 'invalid_argument_read'
            continue
        transfer = dict(caller=call['caller'], call_offset=call['offset'], kotlin=decl,
                        rust=link['rust'], nested=call['nested'], result_type=call['result_type'],
                        argument_to_rust=[[args[i+1], j] for i, j in link['arguments']],
                        return_to_call=link['return_candidate'], candidate_only=True)
        if 'ir_end' in call:
            transfer['call_end'] = call['ir_end']
        transfers.append(transfer)
    graph['jni_flow_candidates'] = transfers
    graph['jni_handle_flow'] = _handle_flow(graph, invalid_ranges)
