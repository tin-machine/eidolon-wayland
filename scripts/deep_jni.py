"""Join static JNI wrappers. Descriptor shape checks are not ABI proofs."""
import re
from collections import Counter, defaultdict

from deep_jvm import escape, extract
from deep_native_syntax import STATUS_METHODS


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


def _callback_signature(types):
    # Unit is void only in a non-null return position. Keep the native
    # declaration and registration profile unchanged.
    result = signature(types)
    if result is None:
        return None
    args, returns = result.split(')', 1)
    args = args.replace('V', 'Lkotlin/Unit;') if any(
        t in ('Unit', 'Unit?') for t in types[:-1]) else args
    if types[-1] == 'Unit?':
        returns = 'Lkotlin/Unit;'
    return args + ')' + returns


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


def _unobserved_kotlin(data):
    # Keep original graph indices. Without K2 input all syntax declarations
    # remain eligible for the existing name-only candidate profile.
    if 'k2_files' not in data:
        return set()
    files = set(data['k2_files'])
    return {i for i, fn in enumerate(data['functions']) if fn.get('path') not in files}


def _method_name(fn, fallback=''):
    # Kotlin backticks delimit the source identifier, not the JVM method name.
    return fn.get('name', fallback).strip('`')


def dynamic_links(graph, evidence):
    """Resolve only literal registration and static callback shapes."""
    rust = graph['rust']['functions']
    kotlin = graph['kotlin']['functions']
    excluded = _unobserved_kotlin(graph['kotlin'])
    missing = {r['kotlin'] for r in graph['jni_unresolved']
               if r['reason'] == 'missing_or_ambiguous_rust_name'}
    for row in graph['rust'].get('boundaries', []):
        if 'owner' not in row:
            continue
        registration = 'implementation' in row
        shape = signature if registration else _callback_signature
        matches = [i for i, fn in enumerate(kotlin)
                   if i not in excluded and (not registration or 'jni_name' in fn)
                   and fn.get('jvm_owner') == row['owner']
                   and _method_name(fn) == row['name']
                   and shape(fn.get('kotlin_types', [])) == row['descriptor']]
        if not registration:
            # An explicit extension has an extra JVM parameter, so its
            # receiver-less descriptor cannot compete with a plain match.
            # Other unknown shapes still count towards ambiguity.
            plain = [i for i in matches if not kotlin[i].get('callback_extension')]
            if not plain and matches:
                row['reason'] = 'unsupported_callback_receiver'
            matches = plain
            if len(matches) > 1 and any(kotlin[i].get('callback_shape_unknown') for i in matches):
                row['reason'] = 'ambiguous_callback_shape'
        if len(matches) != 1:
            continue
        index = matches[0]
        # A suspend function has an additional JVM Continuation parameter.
        if (kotlin[index].get('suspend') or not kotlin[index].get('jvm_static')
                or ('jni_name' in kotlin[index]) != registration):
            continue
        if not registration and (reason := kotlin[index].get('callback_shape_unknown')):
            row['reason'] = reason
            continue
        if row['owner'] in evidence:
            methods = [m for m in evidence[row['owner']]['methods']
                       if m['name'] == row['name'] and m['descriptor'] == row['descriptor']]
            if (len(methods) != 1 or not methods[0]['static']
                    or ('jni_candidates' in methods[0]) != registration):
                continue
        if registration:
            if index not in missing or not row['implementation']:
                continue
            implementation = row['implementation'].removeprefix('r#')
            candidates = [i for i, f in enumerate(rust)
                          if f['name'].removeprefix('r#') == implementation]
            if len(candidates) != 1 or rust[candidates[0]]['path'] != row['path']:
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
            if method.get('jni_candidates'):
                methods[method['jni_candidates'][0]].append((owner, method))
    exports = defaultdict(list)
    rust = graph['rust']['functions']
    # Keep every namesake for inferred wrappers. Only a listed, explicit
    # export can be distinguished from a plain non-exported declaration.
    rust_names = Counter()
    plain_names = Counter()
    blocked = {r['name'] for r in graph['rust'].get('unresolved_exports', [])}
    registrations = defaultdict(list)
    for row in graph['rust'].get('boundaries', []):
        if 'implementation' in row:
            registrations[row['owner'], row['name'], row['descriptor']].append(row['implementation'])
    for i, function in enumerate(rust):
        # Preserve source spelling in the graph, but compare Rust symbol identities.
        symbol = function['name'].removeprefix('r#')
        rust_names[symbol] += 1
        if 'export' not in function or function['export'] is not None:
            exports[symbol].append(i)
        elif not function.get('export_unknown') and not function.get('partial_file'):
            plain_names[symbol] += 1
    declarations = defaultdict(list)
    kotlin = graph['kotlin']['functions']
    excluded = _unobserved_kotlin(graph['kotlin'])
    links, unresolved = [], []
    for i, function in enumerate(kotlin):
        if 'jni_name' not in function:
            continue
        if i in excluded:
            unresolved.append(dict(name=function['jni_name'], kotlin=i, reason='k2_file_missing'))
            continue
        declarations[function['jni_name']].append(i)
    for short, indices in declarations.items():
        for index in indices:
            def reject(reason):
                unresolved.append(dict(name=short, kotlin=index, reason=reason))

            fn = kotlin[index]
            # The source parameter list omits the JVM Continuation and cannot
            # establish a direct static binding, even without a JVM listing.
            if fn.get('suspend'):
                reject('unsupported_suspend_jni')
                continue
            sig = signature(fn.get('kotlin_types', []))
            possible = [m for owner, m in methods[short]
                        if owner == fn.get('jvm_owner', owner)
                        and m['name'] == _method_name(fn, m['name'])]
            if not possible and fn.get('jvm_owner') in evidence:
                reject('missing_native_in_listing')
                continue
            overloaded = len(possible) > 1 or len(indices) > 1
            if overloaded and (not sig or len(indices) != len(possible) or exports[short]
                               or sum(signature(kotlin[i].get('kotlin_types', [])) == sig
                                      for i in indices) != 1):
                reject('ambiguous_source_or_overload')
                continue
            names = [short]
            desc = None
            listed_static = None
            if possible:
                matching = [m for m in possible if not sig or sig == m['descriptor']]
                if len(matching) != 1:
                    reject('descriptor_mismatch')
                    continue
                names = matching[0]['jni_candidates']
                desc = matching[0]['descriptor']
                listed_static = matching[0]['static']
            direct_match = False
            if (desc and desc == sig and not overloaded and fn.get('jvm_static')
                    and len(exports[short]) == 1):
                direct = rust[exports[short][0]]
                direct_match = ('macro' not in direct and not direct.get('partial_file')
                                and check_shape(direct.get('export'), desc) == 'compatible_shape')
            # A unique explicit export can supply a name observation, but a
            # contradictory listing cannot establish a traversable JNI binding.
            static_mismatch = (listed_static is not None and 'jvm_static' in fn
                               and fn['jvm_static'] != listed_static)
            if static_mismatch and not direct_match:
                reject('jvm_static_mismatch')
                continue
            # A source signature can veto a short/long collision, but without
            # javap it cannot establish a new long-name edge.
            identities = names if possible or not sig else [
                short, short + '__' + escape(sig[1:sig.index(')')])]
            count = sum(rust_names[n] for n in identities)
            # A unique direct short export and a matching static JVM listing
            # establish a JNI candidate, not the identity of a same-named MIR body.
            # Keep long-name collisions and inferred macro exports conservative.
            if direct_match and listed_static:
                count -= plain_names[short]
            if count > 1 or blocked.intersection(identities):
                reject('ambiguous_or_unsupported_rust_export')
                continue
            registered = registrations[fn.get('jvm_owner'), _method_name(fn), sig]
            if len(registered) > 1 or (registered and count):
                reject('ambiguous_jni_registration')
                continue
            if registered == [None]:
                reject('unresolved_registration_pointer')
                continue
            targets = [(name, r) for name in names for r in exports[name]]
            if len(targets) != 1:
                reject('missing_or_ambiguous_rust_name')
                continue
            name, target = targets[0]
            if short in STATUS_METHODS and (
                    not fn.get('jvm_static') or sig != '(J)I'
                    or check_shape(rust[target].get('export'), sig) != 'compatible_shape'):
                reject('unsupported_status_wrapper_shape')
                continue
            link = dict(kotlin=index, rust=target, resolution=(
                'long_name_candidate' if name != short else 'short_name_candidate'))
            if static_mismatch:
                link.update(name_only=True, reason='jvm_static_mismatch',
                            javap_static=listed_static)
            elif desc:
                link['descriptor'] = desc
                if 'export' in rust[target]:
                    shape = check_shape(rust[target]['export'], desc)
                    if shape == 'mismatch':
                        reject('rust_shape_mismatch')
                        continue
                    link['rust_shape'] = shape
                    if shape == 'compatible_shape':
                        link['javap_static'] = listed_static
                        link['arguments'] = [[i, i + 2] for i in range(
                            len(rust[target]['export']['parameters']) - 2)]
                        link['return_candidate'] = not desc.endswith('V')
            links.append(link)
    graph.update(jni_candidates=links, jni_unresolved=unresolved)
    dynamic_links(graph, evidence)
    if evidence:
        graph.update(external_javap=evidence, external_revision_verified=False)
