"""Deterministic, byte-bounded bidirectional traversal of the candidate graph."""
from collections import Counter, defaultdict
import json


def encoded_size(value):
    return len(json.dumps(value, separators=(',', ':')).encode()) + 1


def neighborhood(graph, symbol, hops=1, limit=80, edge_limit=160, max_bytes=65536,
                 direction='both'):
    if not (0 <= hops <= 3 and 1 <= limit <= 500 and 1 <= edge_limit <= 2000
            and 1024 <= max_bytes <= 1048576 and direction in ('both', 'in', 'out')):
        raise ValueError('invalid neighborhood bounds')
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
                      test_candidate=any(part.lower().startswith('test')
                                         for part in node['path'].split('/')))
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
    if 'evidence' in graph:
        result['evidence'] = graph['evidence']
        if 'semantic_scope' in graph:
            result['semantic_scope'] = graph['semantic_scope']
    if 'external_javap' in graph:
        result['external_revision_verified'] = False
    used = encoded_size(result)
    if used > max_bytes:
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
    return result
