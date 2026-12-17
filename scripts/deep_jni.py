"""Join static JNI wrappers. Descriptor shape checks are not ABI proofs."""
import re
from collections import defaultdict

from deep_jvm import extract


RUST = {'jboolean': 'Z', 'jint': 'I', 'jlong': 'J', 'JString': 'Ljava/lang/String;',
        'JByteArray': '[B', 'JFloatArray': '[F', '()': 'V'}
KOTLIN = {'Boolean': 'Z', 'Int': 'I', 'Long': 'J', 'String': 'Ljava/lang/String;',
          'FloatArray': '[F', 'ByteArray': '[B', 'Unit': 'V', 'Context': 'Landroid/content/Context;',
          'android.view.Surface': 'Landroid/view/Surface;'}


def signature(types):
    values = [KOTLIN.get(t.rstrip('?')) for t in types]
    if not values or None in values or any(t.endswith('?') and v in ('I', 'J', 'Z')
                                          for t, v in zip(types, values)):
        return None
    return '(' + ''.join(values[:-1]) + ')' + values[-1]


def check_shape(export, descriptor):
    if not export or export['parameters'][:2] != ['EnvUnowned', 'JClass']:
        return 'unknown'
    actual = [t.split('::')[-1] for t in export['parameters'][2:] + [export['return']]]
    expected = re.findall(r'\[*(?:L[^;]+;|[BCDFIJSZV])', descriptor)
    if len(expected) != len(actual):
        return 'mismatch'
    for t, wanted in zip(actual, expected):
        if t == 'JObject' and wanted.startswith('L'):
            continue
        if t not in RUST:
            return 'unknown'
        if RUST[t] != wanted:
            return 'mismatch'
    return 'compatible_shape'


def dynamic_links(graph, evidence):
    """Resolve only literal registration and static callback shapes."""
    rust = graph['rust']['functions']
    kotlin = graph['kotlin']['functions']
    for row in graph['rust'].get('boundaries', []):
        if 'owner' not in row:
            continue
        registration = 'implementation' in row
        matches = [i for i, fn in enumerate(kotlin)
                   if fn.get('jvm_owner') == row['owner'] and fn.get('jvm_static')
                   and fn['name'] == row['name'] and ('jni_name' in fn) == registration
                   and signature(fn['kotlin_types']) == row['descriptor']]
        if len(matches) != 1:
            continue
        if row['owner'] in evidence:
            methods = evidence[row['owner']]['methods']
            if not any(m['name'] == row['name'] and m['descriptor'] == row['descriptor']
                       and ('jni_candidates' in m) == registration for m in methods):
                continue
        index = matches[0]
        if registration:
            candidates = [i for i, f in enumerate(rust)
                          if f['name'] == row['implementation'] and f['path'] == row['path']]
            if len(candidates) != 1:
                continue
            target = candidates[0]
            shape = check_shape(rust[target].get('extern_abi'), row['descriptor'])
            if shape != 'compatible_shape':
                continue
            row['resolution'] = 'registration_candidate'
            graph['jni_unresolved'] = [r for r in graph['jni_unresolved'] if not (
                r['kotlin'] == index and r['reason'] == 'missing_or_ambiguous_rust_name')]
        else:
            target = row['caller']
            row['resolution'] = 'callback_candidate'
        graph['jni_candidates'].append(dict(kotlin=index, rust=target, descriptor=row['descriptor'],
            resolution=row['resolution'], boundary_line=row['line'], boundary_path=row['path']))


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
    rust = graph['rust']['functions']
    for i, function in enumerate(rust):
        if 'export' not in function or function['export'] is not None:
            exports[function['name']].append(i)
    declarations = defaultdict(list)
    kotlin = graph['kotlin']['functions']
    for i, function in enumerate(kotlin):
        if 'jni_name' in function:
            declarations[function['jni_name']].append(i)
    links, unresolved = [], []
    for short, indices in declarations.items():
        for index in indices:
            def reject(reason):
                unresolved.append(dict(name=short, kotlin=index, reason=reason))

            sig = signature(kotlin[index].get('kotlin_types', []))
            possible = methods[short]
            if not possible and kotlin[index].get('jvm_owner') in evidence:
                reject('missing_native_in_listing')
                continue
            overloaded = len(possible) > 1 or len(indices) > 1
            if overloaded and (not sig or len(indices) != len(possible) or exports[short]):
                reject('ambiguous_source_or_overload')
                continue
            names = [short]
            desc = None
            if possible:
                matching = [m for m in possible if not sig or sig == m['descriptor']]
                if len(matching) != 1:
                    reject('descriptor_mismatch')
                    continue
                names = matching[0]['jni_candidates']
                desc = matching[0]['descriptor']
            targets = [(name, r) for name in names for r in exports[name]]
            if len(targets) != 1:
                reject('missing_or_ambiguous_rust_name')
                continue
            name, target = targets[0]
            link = dict(kotlin=index, rust=target, resolution=(
                'long_name_candidate' if name != short else 'short_name_candidate'))
            if desc:
                link['descriptor'] = desc
                if 'export' in rust[target]:
                    shape = check_shape(rust[target]['export'], desc)
                    if shape == 'mismatch':
                        reject('rust_shape_mismatch')
                        continue
                    link['rust_shape'] = shape
                    if shape == 'compatible_shape':
                        link['javap_static'] = matching[0]['static']
                        link['arguments'] = [[i, i + 2] for i in range(
                            len(rust[target]['export']['parameters']) - 2)]
                        link['return_candidate'] = not desc.endswith('V')
            links.append(link)
    graph.update(jni_candidates=links, jni_unresolved=unresolved)
    dynamic_links(graph, evidence)
    if evidence:
        graph.update(external_javap=evidence, external_revision_verified=False)
