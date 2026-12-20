"""Import optional, explicitly pinned compiler observations. No build subprocesses."""
import base64
import hashlib
import json
from collections import defaultdict
from functools import lru_cache
from pathlib import PurePosixPath
from urllib.parse import unquote, urlsplit


INPUTS = frozenset(('host.lsif', 'cargo-host.json', 'kotlin.tsv', 'bridge.javap', 'model.mir',
                    'kotlin.tsv.classpath'))


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def resolve(call, target, kind):
    # Never mix name-only candidates with a declaration selected by a compiler.
    call.update(resolution=kind, candidates=[target], candidate_count=1)


def _local_lsif_path(uri):
    try:
        parts = urlsplit(uri)
        if parts.scheme != 'file' or parts.netloc or parts.query or parts.fragment:
            return None
        path = unquote(parts.path, errors='strict')
    except ValueError:
        return None
    if not path.startswith('/') or path.startswith('//') or '\0' in path:
        return None
    local = PurePosixPath(path)
    return local if '..' not in local.parts else None


def _lsif_type_definitions(source, docs, queries, results, anchors, token_documents,
                           conflicting_documents, read_source, conflicts):
    """Return token-level type-definition locations, never inferred type strings."""
    if not queries:
        return {}

    def records():
        # Production input is a seekable manifest file. Reiterable fixtures
        # can also be read again without buffering the LSIF dump.
        if hasattr(source, 'seek'):
            source.seek(0)
        return map(json.loads, source)

    next_nodes = defaultdict(set)
    result_sets = set()
    items = defaultdict(set)
    invalid_items = set()
    for row in records():
        label = row['label']
        if label == 'next':
            next_nodes[row['outV']].add(row['inV'])
        elif label == 'resultSet':
            result_sets.add(row['id'])
        elif label == 'item' and row['outV'] in results:
            group = row['outV']
            if row.get('property') is not None or not row['inVs']:
                invalid_items.add(group)
            else:
                items[group].update((row.get('document'), i) for i in row['inVs'])

    def target(ids):
        if len(ids) != 1 or not ids.isdisjoint(conflicts):
            return 'lsif_type_ambiguous_range'
        node = next(iter(ids))
        seen = set()
        groups = set()
        while True:
            if node in conflicts:
                return 'lsif_type_invalid_next'
            if node in seen or len(seen) == 16:
                return 'lsif_type_invalid_next'
            seen.add(node)
            groups.update(queries.get(node, ()))
            following = next_nodes.get(node)
            if not following:
                break
            if len(following) != 1 or not following <= result_sets:
                return 'lsif_type_invalid_next'
            node = next(iter(following))
        if not groups:
            return 'lsif_type_definition_missing'
        if len(groups) != 1:
            return 'lsif_type_conflicting_results'
        group = next(iter(groups))
        if group not in results or group in invalid_items:
            return 'lsif_type_invalid_result'
        if group in conflicts:
            return 'lsif_type_conflicting_results'
        targets = items.get(group, ())
        if not targets:
            return 'lsif_type_target_missing'
        if len(targets) != 1:
            return 'lsif_type_ambiguous_target'
        return next(iter(targets))

    sites = {key: target(ids) for key, ids in anchors.items()}
    wanted = {value[1] for value in sites.values() if isinstance(value, tuple)}
    anchored = {key: next(iter(anchors[key])) for key, value in sites.items()
                if isinstance(value, tuple)}
    relevant = wanted | set(anchored.values())
    owners = defaultdict(set)
    locations = {}

    @lru_cache(maxsize=1)
    def lines(path):
        return read_source(path).split(b'\n')

    def boundary(path, line, column):
        rows = lines(path)
        if line >= len(rows):
            return False
        raw = rows[line]
        if line < len(rows) - 1:
            raw = raw.removesuffix(b'\r')
        units = raw.decode().encode('utf-16-le')
        offset = 2 * column
        # A position may be at EOL but not between a surrogate pair.
        return offset == len(units) or (offset < len(units)
                                       and not 0xDC <= units[offset + 1] <= 0xDF)

    if wanted:
        # Resolve only the selected target ranges in a second scan. In
        # particular, a definition need not be in the function index.
        document = None
        for row in records():
            if row['label'] == 'document':
                document = row['id']
            elif row['label'] == 'contains':
                for identifier in row['inVs']:
                    if identifier in relevant:
                        owners[identifier].add(row['outV'])
            elif row['label'] == 'range' and row['id'] in wanted:
                identifier = row['id']
                if identifier in locations:
                    locations[identifier] = None
                    continue
                locations[identifier] = None
                start, end = row.get('start'), row.get('end')
                if not isinstance(start, dict) or not isinstance(end, dict):
                    continue
                a = (start.get('line'), start.get('character'))
                b = (end.get('line'), end.get('character'))
                if (document in docs and all(type(n) is int and n >= 0 for n in (*a, *b))
                        and a < b):
                    locations[identifier] = (document, dict(
                        source='rust_analyzer_lsif_type_definition', path=docs[document],
                        line=a[0] + 1, column=a[1], end_line=b[0] + 1, end_column=b[1]))
    for key, value in sites.items():
        if isinstance(value, tuple):
            document, identifier = value
            location = locations.get(identifier)
            anchor = anchored[key]
            anchor_document = token_documents[key, anchor]
            owner = owners.get(anchor)
            if identifier in conflicts:
                sites[key] = 'lsif_type_unmapped_target'
            elif document in conflicting_documents or anchor_document in conflicting_documents:
                sites[key] = 'lsif_type_document_conflict'
            elif ((owner and owner != {anchor_document})
                  or (identifier in owners and owners[identifier] != {document})):
                sites[key] = 'lsif_type_document_mismatch'
            elif not location or location[0] != document:
                sites[key] = 'lsif_type_unmapped_target'
            elif read_source is None:
                sites[key] = 'lsif_type_source_unavailable'
            else:
                span = location[1]
                path = span['path']
                sites[key] = (span if boundary(path, span['line'] - 1, span['column'])
                              and boundary(path, span['end_line'] - 1, span['end_column'])
                              else 'lsif_type_target_out_of_bounds')
    return sites


def _lsif_conflicts(source):
    # Check before joining items: a later vertex may invalidate a prior ID.
    # Track only the vertices used by the token and reference joins.
    seen, repeated = set(), set()
    for raw in source:
        row = json.loads(raw)
        label = row['label']
        if 'id' in row and (label in ('range', 'resultSet') or label.endswith('Result')):
            identifier = row['id']
            if identifier in seen:
                repeated.add(identifier)
            seen.add(identifier)
    if hasattr(source, 'seek'):
        source.seek(0)
    if not repeated:
        return set(), set(), set()
    # Keep locations for repeated IDs only, not a copy of the entire LSIF dump.
    del seen
    vertices, conflicts = {}, set()
    locations, local_conflicts = {}, set()
    document = None
    for raw in source:
        row = json.loads(raw)
        label = row['label']
        if label == 'document':
            document = row['id']
        if row.get('id') not in repeated:
            continue
        if label == 'range':
            vertex = (label, document, row.get('start'), row.get('end'))
            local = (row['id'], document)
            # Reference edges use a document and start, independently of
            # whether the full token range is valid for a type query.
            if locations.setdefault(local, vertex[2]) != vertex[2]:
                local_conflicts.add(local)
        elif label == 'resultSet' or label.endswith('Result'):
            vertex = (label,)
        else:
            continue
        if vertices.setdefault(row['id'], vertex) != vertex:
            conflicts.add(row['id'])
    if hasattr(source, 'seek'):
        source.seek(0)
    return conflicts, local_conflicts, locations.keys()


def rust_references(data, source, read_source=None):
    """Join rust-analyzer LSIF 0.5 item edges on referenceResult, not spelling."""
    declarations = defaultdict(set)
    calls = defaultdict(list)
    for i, f in enumerate(data['functions']):
        declarations[f['path'], f['line'], f['column']].add(i)
    for call in data['calls']:
        path = data['functions'][call['caller']]['path']
        calls[path, call['line'], call['column']].append(call)
    docs = {}
    document_uris = {}
    conflicting_documents = set()
    positions = {}
    ambiguous_positions = defaultdict(set)
    ambiguous_references = defaultdict(set)
    if not hasattr(source, 'seek') and iter(source) is source:
        source = list(source)
    conflicts, local_conflicts, repeated_ranges = _lsif_conflicts(source)
    qualified_positions = {}
    mismatched = set()
    definitions = defaultdict(set)
    incomplete = set()
    inconsistent_references = set()
    references = defaultdict(set)
    type_queries = defaultdict(set)
    type_results = set()
    reference_results = set()
    token_ranges = defaultdict(set)
    token_documents = {}
    root = None
    # File coverage includes tracked files with no indexed functions.
    paths = set(data['sources']) if 'sources' in data else {f['path'] for f in data['functions']}
    current = current_doc = None
    for raw in source:
        record = json.loads(raw)
        label = record['label']
        if label == 'metaData':
            if (root or record['positionEncoding'] != 'utf-16' or record['version'] != '0.5.0'
                    or record['toolInfo']['name'] != 'rust-analyzer'):
                raise ValueError('unsupported LSIF producer or encoding')
            root = _local_lsif_path(record['projectRoot'])
            if root is None:
                raise ValueError('unsupported LSIF project root URI')
            data['lsif_tool'] = record['toolInfo']
        elif label == 'document':
            if not root:
                raise ValueError('missing LSIF metadata')
            current_doc = record['id']
            uri = record['uri']
            # Record every URI, even if it cannot map to a tracked blob.
            if document_uris.setdefault(current_doc, uri) != uri:
                conflicting_documents.add(current_doc)
            path = _local_lsif_path(uri)
            current = str(path.relative_to(root)) if path is not None and path.is_relative_to(root) else None
            if current in paths:
                docs[current_doc] = current
        elif label == 'range' and current in paths:
            start = record.get('start')
            if not isinstance(start, dict) or any(
                    type(start.get(k)) is not int or start[k] < 0 for k in ('line', 'character')):
                continue
            key = (current, start['line'] + 1, start['character'])
            if key in declarations or key in calls:
                # A reference item supplies a document, while next edges do not.
                local = (record['id'], current_doc)
                if local in local_conflicts:
                    ambiguous_positions[key].add(local)
                elif record['id'] in conflicts:
                    qualified_positions[local] = key
                else:
                    positions[record['id']] = (current_doc, key)
            sites = calls.get(key, ())
            if len(sites) == 1 and sites[0].get('spelling'):
                width = len(sites[0]['spelling'].encode('utf-16-le')) // 2
                # A start-only join is not enough: an enclosing range can
                # start at the same token and describe something else.
                if record.get('end') == dict(line=key[1] - 1, character=key[2] + width):
                    token_ranges[key].add(record['id'])
                    token_documents[key, record['id']] = current_doc
        elif label == 'textDocument/typeDefinition':
            type_queries[record['outV']].add(record['inV'])
        elif label == 'typeDefinitionResult':
            type_results.add(record['id'])
        elif label == 'referenceResult':
            reference_results.add(record['id'])
        elif label == 'item' and record.get('property') in ('definitions', 'references'):
            kind, group = record['property'], record['outV']
            for identifier in record['inVs']:
                if kind == 'references' and identifier in conflicts:
                    local = (identifier, record.get('document'))
                    ambiguous_references[local].add(group)
                    if local not in repeated_ranges:
                        mismatched.add(identifier)
                position = positions.get(identifier)
                key = qualified_positions.get((identifier, record.get('document')))
                if position and position[0] == record.get('document'):
                    key = position[1]
                if kind == 'definitions':
                    if key in declarations:
                        definitions[group].update(declarations[key])
                    else:
                        # An external, unindexed or mismatched definition must not
                        # make the remaining local definition appear unique.
                        incomplete.add(group)
                elif key in calls:
                    references[key].add(group)
                elif position and position[1] in calls:
                    # The range still identifies a call site. Dropping a conflicting
                    # document would make another reference group look unique.
                    inconsistent_references.add(position[1])
    if not root:
        raise ValueError('empty LSIF')
    inconsistent_references.update(key for (identifier, _), key in qualified_positions.items()
                                   if identifier in mismatched and key in calls)
    covered = set(docs.values())
    ranges = {key for _, key in positions.values()} | set(qualified_positions.values())
    types = _lsif_type_definitions(source, docs, type_queries, type_results, token_ranges,
                                  token_documents, conflicting_documents, read_source, conflicts)
    # Legacy reference items need not have a result vertex. However, a
    # type-query destination cannot use that fallback without an explicit
    # referenceResult, and a typeDefinitionResult is never a reference.
    type_destinations = {group for groups in type_queries.values() for group in groups}
    non_reference_groups = type_results | (type_destinations - reference_results)
    for key, sites in calls.items():
        if len(sites) != 1:
            type_observation = 'lsif_ambiguous_syntax_site'
        elif key[0] not in covered:
            type_observation = 'lsif_file_missing'
        elif type_queries and key not in token_ranges:
            type_observation = 'lsif_type_token_range_missing'
        else:
            type_observation = types.get(key, 'lsif_type_definition_missing')
        groups = references.get(key, set())
        candidates = {i for group in groups for i in definitions.get(group, ())}
        if len(sites) != 1:
            reason = 'lsif_ambiguous_syntax_site'
        elif key[0] not in covered:
            reason = 'lsif_file_missing'
        elif key in ambiguous_positions and (not groups or any(
                ambiguous_references[vertex] - groups for vertex in ambiguous_positions[key])):
            reason = 'lsif_ambiguous_range'
        elif key not in ranges:
            reason = 'lsif_range_missing'
        elif key in inconsistent_references:
            reason = 'lsif_reference_document_mismatch'
        elif not groups:
            reason = 'lsif_reference_missing'
        elif len(groups) != 1:
            reason = 'lsif_ambiguous_reference'
        elif groups & non_reference_groups:
            reason = 'lsif_reference_type_result'
        elif groups & incomplete:
            reason = 'lsif_unmapped_definition'
        elif not candidates:
            reason = 'lsif_definition_missing'
        elif len(candidates) != 1:
            reason = 'lsif_ambiguous_definition'
        else:
            reason = None
        for call in sites:
            if isinstance(type_observation, dict):
                call['type_definition'] = type_observation
            else:
                call['type_definition_unknown'] = type_observation
            if reason:
                call['reference_unknown'] = reason
            else:
                target = next(iter(candidates))
                resolve(call, target, 'rust_analyzer_reference')
                call['type_unknown'] = 'lsif_result_type_not_imported'
                member = data['functions'][target].get('trait_member')
                if member:
                    # A trait signature is not an implementation. Never enumerate
                    # same-spelled methods as possible dispatch targets.
                    call['trait_impl_candidates'] = [target] if member['role'] == 'implementation' else []
                    call['dispatch_unknown'] = ('lsif_reference_only' if call['trait_impl_candidates']
                                                else 'trait_declaration_only')
    data['lsif_files'] = sorted(covered)


def kotlin_references(data, source):
    """K2 IR offsets and Kotlin PSI offsets count UTF-16 code units."""
    declarations = defaultdict(list)
    for i, fn in enumerate(data['functions']):
        declarations[fn['path'], fn['name']].append(i)
    calls = {}
    for call in data['calls']:
        key = (data['functions'][call['caller']]['path'], call['offset'])
        calls[key] = None if key in calls else call
    gaps = {}
    observed = defaultdict(list)
    unmatched_sites = defaultdict(list)
    events = []
    files = set()
    for row in source:
        kind, path, *fields = (base64.b64decode(x, validate=True).decode()
                               for x in row.rstrip(b'\r\n').split(b'\t'))
        if kind == 'file':
            files.add(path)
            continue
        start, end = map(int, fields[:2])
        scope = {}
        foreign_site = False
        # Older observations have no owner tag. Never interpret an argument
        # offset or a control operand as an enclosing function position.
        if fields[2:3] == ['@owner']:
            owner_start, owner_end = map(int, fields[3:5])
            if not 0 <= owner_start <= start < end <= owner_end:
                raise ValueError('invalid K2 boundary owner span')
            scope['owner_span'] = [owner_start, owner_end]
            del fields[2:5]
            site = calls.get((path, start))
            if site is not None:
                caller = data['functions'][site['caller']]
                foreign_site = not (caller['start'] <= owner_start < owner_end <= caller['end'])
        if kind != 'call':
            if kind not in ('read', 'write', 'try', 'branch', 'throw', 'loop', 'return',
                            'define', 'suspend', 'local_argument', 'unmatched_ir_call',
                            'incomplete_control'):
                raise ValueError('unknown K2 IR event')
            # Initializer diagnostics are not source offsets. Keep the existing
            # control veto and separate its optional detail from numeric operands.
            if (kind == 'incomplete_control' and len(fields) == 3 and fields[2] in (
                    'initializer_reentry', 'initializer_unresolved', 'initializer_search_limit')):
                scope['initializer_reason'] = fields.pop()
            if kind == 'unmatched_ir_call' and not foreign_site:
                unmatched_sites[path, start].append((end, scope))
            events.append(dict(kind=kind, path=path, start=start, end=end,
                               operands=fields[2:], **scope))
            continue
        dest, position, name, result, suspend, args = fields[2:]
        if suspend not in ('true', 'false'):
            raise ValueError('invalid K2 suspend flag')
        # Only an entirely empty field means zero arguments. Never renumber
        # argument slots by discarding a missing offset.
        slots = args.split(',') if args else []
        if '' in slots:
            raise ValueError('missing K2 argument offset')
        offsets = [int(slot) for slot in slots]
        targets = [i for i in declarations[dest, name]
                   if data['functions'][i]['start'] <= int(position) <= data['functions'][i]['offset']]
        if foreign_site:
            # This is a boundary of the IR owner, not a reference at the
            # coincident syntax site in a different function.
            gaps[path, start] = 'k2_foreign_owner'
            events.append(dict(kind='unmatched_ir_call', path=path, start=start,
                               end=end, operands=[], **scope))
            continue
        # Retain failed joins too: a syntax index can omit recursive or implicit calls.
        observed[path, start].append((end, dest, targets, result, suspend, offsets, scope, position))
    if not files or not files <= set(data['sources']):
        raise ValueError('K2 input outside tracked source set')
    for (path, start), observations in observed.items():
        end, dest, targets, result, suspend, offsets, scope, position = observations[0]
        call = calls.get((path, start))
        # Check after reading all file records: a callee may occur later in the TSV.
        # In which(1) + which("value"), the external plus and the first
        # call share a start. Only an exact syntax end and a common tagged
        # owner distinguish the inner call from a strictly larger boundary.
        # Keep that boundary in events so it still vetoes a handle join.
        conflict = any(
            not (scope and scope == other_scope and end < other_end
                 and call is not None and call.get('syntax_end') == end)
            for other_end, other_scope in unmatched_sites.get((path, start), ()))
        # An enclosing operator can be the only observed IrCall at this
        # start. Its declaration and result type do not belong to the inner call.
        overrun = call is not None and end > call.get('syntax_end', end)
        if overrun and len(targets) == 1:
            # Position-only inputs omit both selector and expression context.
            # Indexed syntax always supplies spelling, including for operands.
            # Preserve the IR end for the independent JNI caller-bound checks.
            target = data['functions'][targets[0]]
            position_only = 'spelling' not in call and 'standalone_call' not in call
            direct = call.get('standalone_call') and target['name'] == call.get('spelling')
            if (target.get('jni_name') and target.get('jvm_static')
                    and (position_only or direct)):
                overrun = False
        # Legacy rows have no owner-span validation. Keep invalid observations
        # for conflict detection and caller diagnostics, never as references.
        invalid_span = not 0 <= start < end
        if (conflict or invalid_span or overrun or path not in files or dest not in files
                or call is None or len(observations) != 1 or len(targets) != 1):
            if conflict or len(observations) != 1:
                gaps[path, start] = 'k2_conflicting_observations'
            elif invalid_span:
                gaps[path, start] = 'k2_invalid_call_span'
            elif overrun:
                gaps[path, start] = 'k2_call_span_mismatch'
            elif dest not in files:
                gaps[path, start] = 'k2_target_file_missing'
            elif len(targets) != 1:
                gaps[path, start] = ('k2_ambiguous_declaration' if targets
                                     else 'k2_declaration_missing')
            # A missing start can group observations from different callers.
            # Preserve every end anchor, independently of the TSV row order.
            for row in sorted(observations, key=lambda item: item[0]):
                rejected = dict(kind='unmatched_ir_call', path=path, start=start,
                                end=row[0], operands=[], **row[6])
                # Diagnostic only: do not restore a rejected call edge.
                if len(row[2]) == 1:
                    rejected['rejected_target'] = row[2][0]
                events.append(rejected)
            continue
        resolve(call, targets[0], 'k2_ir_reference')
        call.update(result_type=result, suspend=suspend == 'true', ir_end=end,
                    ir_declaration_offset=int(position), argument_offsets=offsets, **scope)
        if not result.strip():
            call['type_unknown'] = 'empty_ir_result_type'
        elif any(marker in result for marker in ('ERROR TYPE', 'ERROR CLASS', 'IrErrorType')):
            call['type_unknown'] = 'error_ir_result_type'
    for call in data['calls']:
        if call.get('resolution') == 'k2_ir_reference':
            continue
        path = data['functions'][call['caller']]['path']
        key = (path, call['offset'])
        if path not in files:
            reason = 'k2_file_missing'
            # Retain only a diagnostic at a unique observed syntax site.
            # Out-of-set events must not supply control or data-flow edges.
            if calls[key] is not None and (key in observed or key in unmatched_sites):
                call['unmatched_ir_call'] = True
        elif calls[key] is None:
            reason = 'k2_ambiguous_syntax_site'
        elif key in gaps:
            reason = gaps[key]
        elif key in unmatched_sites:
            reason = 'k2_unmatched_ir_call'
        else:
            reason = 'k2_call_missing'
        call['reference_unknown'] = reason
    # File records may follow their events. Only the completed source set
    # can authorize an event to contribute to a function summary.
    scoped_events = [event for event in events if event['path'] in files]
    if len(scoped_events) != len(events):
        data['ir_events_outside_k2_files'] = len(events) - len(scoped_events)
    data.update(ir_events=scoped_events, k2_files=sorted(files))


def semantic_scope(graph):
    """Keep syntax fallback separate from an unsuccessful compiler join."""
    evidence = graph.get('evidence', {})
    scope = dict(
        rust=dict(result_type='not_imported', runtime_dispatch='unknown',
                  trait_implementations='lsif_definition_with_impl_syntax_only',
                  cargo_metadata='cargo' in graph),
        kotlin=dict(analysis_api='not_collected', classpath_recorded='classpath' in evidence,
                    result_type=('ir_call_render_only' if 'k2_files' in graph['kotlin']
                                 else 'not_observed')))
    for language, files_key, provider, missing in (
            ('rust', 'lsif_files', 'rust_analyzer_reference', 'lsif_not_supplied'),
            ('kotlin', 'k2_files', 'k2_ir_reference', 'k2_ir_not_supplied')):
        data = graph[language]
        supplied = files_key in data
        scope[language].update(reference=provider if supplied else None,
                               unobserved_files=len(data['sources']) - len(data.get(files_key, ())))
        if not supplied:
            scope[language]['reference_unknown'] = missing
        for call in data['calls']:
            if not supplied:
                call['reference_unknown'] = missing
            elif call['resolution'] != provider:
                # In a compiler profile do not traverse a name match into an
                # unobserved source set, or past an ambiguous observation.
                if call['candidates']:
                    call['syntax_only'] = {k: call[k] for k in (
                        'resolution', 'candidates', 'candidate_count')}
                call.update(resolution='unresolved', candidates=[], candidate_count=0)
    if 'lsif_files' in graph['rust']:
        scope['rust']['type_definition'] = 'lsif_explicit_token_target_only'
    graph['semantic_scope'] = scope


def cargo_profile(metadata):
    root = PurePosixPath(metadata['workspace_root'])
    features = {n['id']: n['features'] for n in (metadata.get('resolve') or {}).get('nodes', [])}
    return [{'name': p['name'],
             'features': sorted(features[p['id']]) if p['id'] in features else None,
             'dependencies': sorted({d['name'] for d in p['dependencies']}),
             'targets': [str(PurePosixPath(t['src_path']).relative_to(root)) for t in p['targets']]}
            for p in metadata['packages'] if p['id'] in metadata['workspace_members']]


def apply(graph, manifest, expected_profile, read_blob=None):
    """Check a trusted producer's manifest; hashes cannot authenticate the producer."""
    raw = manifest.read_bytes()
    spec = json.loads(raw)
    if (spec['revision'] != graph['revision'] or spec['schema'] != 1
            or not expected_profile or expected_profile != spec['profile']):
        raise ValueError('stale compiler evidence or profile mismatch')
    graph['evidence'] = {'profile': expected_profile, 'sha256': hashlib.sha256(raw).hexdigest(),
                         'producer': spec['producer'], 'attested_by_build': False}
    files = spec['inputs']
    if not files or not set(files) <= INPUTS:
        raise ValueError('unsupported evidence inputs')
    graph['evidence']['input_kinds'] = sorted(files)
    listings = []
    for name in sorted(files):
        path = manifest.parent / name
        if path.is_symlink() or not path.is_file() or digest(path) != files[name]:
            raise ValueError('compiler input digest mismatch: ' + name)
        with path.open('rb') as stream:
            if name == 'host.lsif':
                rust = graph['rust']
                read_source = (lambda path: read_blob(rust['sources'][path])) if read_blob else None
                rust_references(rust, stream, read_source)
            elif name == 'kotlin.tsv':
                kotlin_references(graph['kotlin'], stream)
            elif name == 'kotlin.tsv.classpath':
                fingerprint = stream.read().decode().strip()
                if len(fingerprint) != 64 or any(c not in '0123456789abcdef' for c in fingerprint):
                    raise ValueError('expected classpath SHA-256')
                graph['evidence']['classpath'] = fingerprint
            elif name == 'model.mir':
                from deep_mir import attach
                attach(graph, stream.read(), 'native/model/src')
            elif name == 'cargo-host.json':
                graph['cargo'] = cargo_profile(json.load(stream))
            else:
                listings.append(stream.read())
        if digest(path) != files[name]:
            raise ValueError('compiler input changed during analysis')
    return listings
