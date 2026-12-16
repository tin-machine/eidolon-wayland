"""Refine lexical links with optional external javap evidence, not ABI proofs."""
from collections import defaultdict

from deep_jvm import extract


def refine(graph, listings):
    methods = defaultdict(list)
    evidence = {}
    for listing in listings:
        parsed = extract(listing)
        owner = parsed['owner']
        if owner in evidence:
            raise ValueError('duplicate JVM class; use one variant at a time')
        evidence[owner] = parsed
        for method in parsed['methods']:
            if 'jni_candidates' in method:
                methods[method['jni_candidates'][0]].append(method)
    exports = defaultdict(list)
    for i, function in enumerate(graph['rust']['functions']):
        exports[function['name']].append(i)
    declarations = defaultdict(list)
    for i, function in enumerate(graph['kotlin']['functions']):
        if 'jni_name' in function:
            declarations[function['jni_name']].append(i)
    links = []
    unresolved = []
    for short, indices in declarations.items():
        if short not in methods:
            for index in indices:
                links.extend(dict(kotlin=index, rust=r, resolution='short_name_candidate')
                             for r in exports[short])
            continue
        if len(indices) != 1 or len(methods[short]) != 1:
            unresolved.append(dict(name=short, reason='ambiguous_source_or_overload'))
            continue
        method = methods[short][0]
        targets = [(name, r) for name in method['jni_candidates'] for r in exports[name]]
        if len(targets) != 1:
            unresolved.append(dict(name=short, reason='missing_or_ambiguous_rust_name'))
            continue
        name, target = targets[0]
        links.append(dict(kotlin=indices[0], rust=target, descriptor=method['descriptor'],
                          resolution=('long_name_candidate' if name != short
                                      else 'short_name_candidate')))
    graph.update(jni_candidates=links, jni_unresolved=unresolved,
                 external_javap=evidence, external_revision_verified=False)
