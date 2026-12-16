"""Small compiler-backed summaries, not path feasibility or lifetime proofs."""
from collections import Counter, defaultdict


def kotlin(data):
    by_path = defaultdict(list)
    for i, fn in enumerate(data['functions']):
        by_path[fn['path']].append((i, fn))
    summaries = {}
    unmapped = 0
    for event in data.get('ir_events', []):
        pos = event['start']
        possible = [(f['end'] - f['start'], i) for i, f in by_path[event['path']]
                    if f['start'] <= pos < f['end']]
        if not possible:
            unmapped += 1
            continue
        index = str(min(possible)[1])
        summary = summaries.setdefault(index, dict(control=[], data=[], exits=[]))
        operands = event['operands']
        kind = event['kind']
        if kind in ('read', 'write', 'define'):
            operand = int(operands[0])
            if operand >= 0:
                source, target = (pos, operand) if kind == 'write' else (operand, pos)
                summary['data'].append([kind, source, target])
        elif kind in ('branch', 'loop'):
            src, dest = map(int, operands)
            if min(src, dest) >= 0:
                summary['control'].append([kind, src, dest])
        elif kind == 'try':
            body, cleanup, catches = operands
            if int(body) >= 0:
                for offset in catches.split(','):
                    if offset and int(offset) >= 0:
                        summary['control'].append(['exception', int(body), int(offset)])
                if int(cleanup) >= 0:
                    summary['control'].append(['finally', int(body), int(cleanup)])
        else:
            summary['exits'].append([kind, pos])
    return dict(by_kotlin_index=summaries, unmapped_events=unmapped)


def summarize(graph):
    if 'ir_events' in graph['kotlin']:
        graph['kotlin_flow'] = kotlin(graph['kotlin'])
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
    for call in graph['kotlin']['calls']:
        if call['resolution'] != 'k2_ir_reference':
            continue
        decl = call['candidates'][0]
        if len(links[decl]) != 1 or not graph['kotlin']['functions'][decl].get('jvm_static'):
            continue
        link = links[decl][0]
        args = call['argument_offsets']
        if len(args) != len(link['arguments']) + 1 or any(x < 0 for x in args):
            continue
        transfer = dict(caller=call['caller'], call_offset=call['offset'], kotlin=decl,
                        rust=link['rust'], nested=call['nested'], result_type=call['result_type'],
                        argument_to_rust=[[args[i+1], j] for i, j in link['arguments']],
                        return_to_call=link['return_candidate'], candidate_only=True)
        transfers.append(transfer)
    graph['jni_flow_candidates'] = transfers
