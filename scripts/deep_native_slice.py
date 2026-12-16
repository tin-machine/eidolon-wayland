"""Bidirectional navigation of a freshly generated native candidate graph."""
from collections import defaultdict


def neighborhood(graph, symbol, hops=1, limit=80):
    if not 0 <= hops <= 3 or not 1 <= limit <= 500:
        raise ValueError('invalid neighborhood bounds')
    nodes = {}
    adjacency = defaultdict(list)
    omitted = {}

    def connect(source, target, kind, line):
        edge = (source, target, kind, line)
        adjacency[source].append(edge)
        adjacency[target].append(edge)

    for language in ('rust', 'kotlin'):
        data = graph[language]
        for index, function in enumerate(data['functions']):
            nodes[f'{language}:{index}'] = function
        for call in data['calls']:
            source = f"{language}:{call['caller']}"
            missing = call['candidate_count'] - len(call['candidates'])
            if missing:
                omitted[source] = omitted.get(source, 0) + missing
            for target in call['candidates']:
                connect(source, f'{language}:{target}', call['resolution'], call['line'])
    for link in graph['jni_candidates']:
        source = f"kotlin:{link['kotlin']}"
        connect(source, f"rust:{link['rust']}", link['resolution'], nodes[source]['line'])
    if symbol not in nodes:
        raise ValueError('unknown revision-local symbol')
    selected = {symbol: nodes[symbol]}
    frontier = [symbol]
    edges = {}
    truncated = False
    for _ in range(hops):
        following = []
        for current in frontier:
            for edge in adjacency[current]:
                target = edge[1] if current == edge[0] else edge[0]
                if len(edges) >= 2 * limit or (target not in selected and len(selected) >= limit):
                    truncated = True
                    continue
                if target not in selected:
                    selected[target] = nodes[target]
                    following.append(target)
                edges[edge] = None
        frontier = following
    return {'revision': graph['revision'], 'versions': graph['versions'], 'symbol': symbol,
            'nodes': selected, 'edges': list(edges), 'slice_truncated': truncated,
            'graph_omitted_candidates': sum(omitted.values()), 'candidate_only': True}
