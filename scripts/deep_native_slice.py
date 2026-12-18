"""Deterministic, byte-bounded bidirectional traversal of the candidate graph."""
from collections import Counter, defaultdict, deque
import json


def encoded_size(value):
    return len(json.dumps(value, separators=(',', ':')).encode()) + 1


def check_bounds(hops, limit, edge_limit, max_bytes, direction):
    if not (0 <= hops <= 3 and 1 <= limit <= 500 and 1 <= edge_limit <= 2000
            and 1024 <= max_bytes <= 1048576 and direction in ('both', 'in', 'out')):
        raise ValueError('invalid neighborhood bounds')


def _parser_errors(graph):
    return {language: graph[language]['error'] for language in ('rust', 'kotlin')
            if graph[language]['status'] == 'unavailable' and 'error' in graph[language]}


def test_basis(node):
    if node.get('test_marker'):
        return node['test_marker']
    # An external declaration can share a test file with its actual caller,
    # even when its JVM owner or JNI name cannot be resolved.
    if node.get('external') or 'jni_name' in node:
        return None
    path = node['path']
    if (any(part.lower().startswith('test') or part.lower() == 'androidtest'
            for part in path.split('/')) or path.endswith(('Test.kt', 'Tests.kt', '_test.rs'))):
        return 'path'
    return None


def _incoming_references(graph):
    incoming = defaultdict(list)
    for language, provider in [('rust', 'rust_analyzer_reference'), ('kotlin', 'k2_ir_reference')]:
        for call in graph[language]['calls']:
            if (call['resolution'] != provider or call.get('reference_unknown')
                    or call['candidate_count'] != 1 or len(call['candidates']) != 1):
                continue
            site = {k: call[k] for k in ('line', 'column', 'resolution', 'result_type',
                    'type_unknown', 'dispatch_unknown', 'nested', 'suspend') if k in call}
            target = (language, call['candidates'][0])
            incoming[target].append(((language, call['caller']), site))
    # A source name match, a callback, or an opaque registration is not a
    # compiler reference. Only bridge a listed, compatible static candidate.
    for link in graph['jni_candidates']:
        fn = graph['kotlin']['functions'][link['kotlin']]
        if (link['resolution'] not in ('short_name_candidate', 'long_name_candidate')
                or link.get('name_only') or link.get('javap_static') is not True
                or link.get('rust_shape') != 'compatible_shape' or not fn.get('jvm_static')
                or fn.get('suspend') or 'k2_files' not in graph['kotlin']):
            continue
        site = dict(line=fn['line'], column=fn['column'], resolution=link['resolution'],
                    descriptor=link['descriptor'], site_kind='jni_declaration',
                    type_unknown='jni_shape_only')
        incoming['rust', link['rust']].append((('kotlin', link['kotlin']), site))
    return incoming


def add_impact(result, sides, hops, limit, edge_limit, max_bytes):
    """Bounded incoming witnesses. Never join revision-local indices across sides."""
    check_bounds(hops, limit, edge_limit, max_bytes, 'in')
    cuts = dict(hops=False, nodes=False, edges=False, bytes=False)
    report = dict(direction='in', change_basis='declaration_text_absent_at_same_path',
                  jni_scope='listed_compatible_static_candidates_only', hops=hops,
                  max_nodes=limit, max_edges=edge_limit, max_bytes=max_bytes,
                  truncated=False, truncated_by=cuts, candidate_only=True)
    result['semantic_impact'] = report
    for side, (graph, roots) in sides.items():
        gaps = Counter(c['reference_unknown'] for lang in ('rust', 'kotlin')
                       for c in graph[lang]['calls'] if 'reference_unknown' in c)
        report[side] = dict(revision=graph['revision'], schema=graph['schema'],
                            evidence=graph['evidence'], semantic_scope=graph['semantic_scope'],
                            coverage={k: graph[k]['status'] for k in ('rust', 'kotlin')},
                            reference_gaps=dict(gaps), changed_declarations=len(roots), paths=[])
        parser_errors = _parser_errors(graph)
        if parser_errors:
            report[side]['parser_errors'] = parser_errors
    used = encoded_size(result)
    if used > max_bytes:
        raise ValueError('byte budget smaller than diff and provenance')
    selected = set()
    edges = 0
    for side, (graph, roots) in sides.items():
        incoming = _incoming_references(graph)
        rows = report[side]['paths']

        def location(key):
            language, index = key
            fn = graph[language]['functions'][index]
            return dict(symbol=f'{language}:{index}', path=fn['path'], name=fn['name'],
                        line=fn['line'], column=fn['column'])

        pending = deque((root, root, []) for root in roots if root in incoming)
        expanded = {(root, root) for root in roots}
        while pending:
            root, current, path = pending.popleft()
            if len(path) == hops:
                if incoming.get(current):
                    cuts['hops'] = True
                continue
            for caller, site in incoming.get(current, ()):
                extra = {(side, root), (side, caller)} - selected
                if len(selected) + len(extra) > limit:
                    cuts['nodes'] = True
                    continue
                if edges + len(path) + 1 > edge_limit:
                    cuts['edges'] = True
                    continue
                steps = [dict(caller=location(caller), **site), *path]
                fn = graph[caller[0]]['functions'][caller[1]]
                basis = test_basis(fn)
                row = dict(changed=location(root), steps=steps,
                           test_candidate=bool(basis), test_basis=basis)
                cost = encoded_size(row) - int(not rows)
                if used + cost > max_bytes:
                    cuts['bytes'] = True
                    continue
                rows.append(row)
                selected.update(extra)
                used += cost
                edges += len(steps)
                # Retain each observed site, but expand only the first shortest
                # witness for each caller/root pair, including recursive graphs.
                if (root, caller) not in expanded:
                    expanded.add((root, caller))
                    pending.append((root, caller, steps))
    report['truncated'] = any(cuts.values())


def neighborhood(graph, symbol, hops=1, limit=80, edge_limit=160, max_bytes=65536,
                 direction='both'):
    check_bounds(hops, limit, edge_limit, max_bytes, direction)
    nodes = {}
    adjacency = defaultdict(list)
    unresolved = Counter()
    gaps = defaultdict(Counter)
    omitted = 0

    def connect(source, target, evidence):
        edge = dict(source=source, target=target, **evidence)
        if direction != 'in':
            adjacency[source].append(edge)
        if direction != 'out':
            adjacency[target].append(edge)

    for language in ('rust', 'kotlin'):
        data = graph[language]
        for index, function in enumerate(data['functions']):
            nodes[f'{language}:{index}'] = function
        for call in data['calls']:
            source = f"{language}:{call['caller']}"
            syntax = call.get('syntax_only', call)
            omitted += syntax['candidate_count'] - len(syntax['candidates'])
            if not call['candidates']:
                unresolved[source] += 1
                if 'reference_unknown' in call:
                    gaps[source][call['reference_unknown']] += 1
            for target in call['candidates']:
                connect(source, f'{language}:{target}',
                        {k: v for k, v in call.items() if k not in ('caller', 'candidates')})
    for link in graph['jni_candidates']:
        if link.get('name_only'):
            continue
        source = f"kotlin:{link['kotlin']}"
        target = f"rust:{link['rust']}"
        if link['resolution'] == 'callback_candidate':
            source, target = target, source
        line = link.get('boundary_line', nodes[source]['line']) if source.startswith('rust:') else nodes[source]['line']
        connect(source, target, dict(line=line,
            **{k: v for k, v in link.items() if k not in ('rust', 'kotlin')}))
    if symbol not in nodes:
        raise ValueError('unknown revision-local symbol')

    def describe(key):
        node = nodes[key]
        result = dict(node, unresolved_calls=unresolved[key],
                      test_candidate=bool(test_basis(node)))
        if key in gaps:
            result['reference_gaps'] = dict(gaps[key])
        return result

    selected = {symbol: describe(symbol)}
    edges = []
    result = dict(schema=graph['schema'], revision=graph['revision'], versions=graph['versions'],
                  generator=graph['generator'], symbol=symbol, nodes=selected, edges=edges,
                  direction=direction, hops=hops, slice_truncated=False,
                  graph_omitted_candidates=omitted, candidate_only=True,
                  coverage={k: graph[k]['status'] for k in ('rust', 'kotlin')})
    parser_errors = _parser_errors(graph)
    if parser_errors:
        result['parser_errors'] = parser_errors
    if 'evidence' in graph:
        result['evidence'] = graph['evidence']
        if 'semantic_scope' in graph:
            result['semantic_scope'] = graph['semantic_scope']
    if 'external_javap' in graph:
        result['external_revision_verified'] = False
    used = encoded_size(result)
    # Reserve space for the longer flag while adding edges, but don't
    # reject a root that fits if traversal later marks it truncated.
    if used - 1 > max_bytes:
        raise ValueError('byte budget smaller than root and provenance')
    ranks = {'k2_ir_reference': 0, 'rust_analyzer_reference': 0,
             'short_name_candidate': 1, 'long_name_candidate': 1,
             'registration_candidate': 1, 'callback_candidate': 1,
             'lexical_candidate': 2, 'ambiguous': 3}
    frontier = [symbol]
    visited = set()
    for _ in range(hops):
        following = []
        for current in frontier:
            for edge in sorted(adjacency[current], key=lambda e: ranks.get(e['resolution'], 4)):
                if id(edge) in visited:
                    continue
                visited.add(id(edge))
                target = edge['target'] if current == edge['source'] else edge['source']
                if len(edges) >= edge_limit or (target not in selected and len(selected) >= limit):
                    result['slice_truncated'] = True
                    continue
                cost = encoded_size(edge) - int(not edges)
                if target not in selected:
                    new = describe(target)
                    cost += encoded_size({target: new}) - 2
                if used + cost > max_bytes:
                    result['slice_truncated'] = True
                    continue
                if target not in selected:
                    selected[target] = new
                    following.append(target)
                used += cost
                edges.append(edge)
        frontier = following
    # In both directions a boundary node can also point back along an
    # already displayed edge. Only unseen edges imply a hop cutoff.
    if any(id(edge) not in visited for current in frontier for edge in adjacency[current]):
        result['slice_truncated'] = True
    # Compact JSON encodes true with one byte fewer than false.
    if used - int(result['slice_truncated']) > max_bytes:
        raise ValueError('byte budget smaller than root and provenance')
    return result
