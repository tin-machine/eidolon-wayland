"""Import optional, explicitly pinned compiler observations. No build subprocesses."""
import base64
import hashlib
import json
from collections import defaultdict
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


def rust_references(data, source):
    """Join rust-analyzer LSIF 0.5 item edges on referenceResult, not spelling."""
    declarations = {}
    calls = {}
    for i, f in enumerate(data['functions']):
        declarations[f['path'], f['line'], f['column']] = i
    for call in data['calls']:
        path = data['functions'][call['caller']]['path']
        calls[path, call['line'], call['column']] = call
    docs = {}
    positions = {}
    definitions = defaultdict(set)
    references = defaultdict(set)
    root = None
    # Keep only ranges for tracked declaration and invocation positions.
    paths = {f['path'] for f in data['functions']}
    current = None
    for raw in source:
        record = json.loads(raw)
        label = record['label']
        if label == 'metaData':
            if (root or record['positionEncoding'] != 'utf-16' or record['version'] != '0.5.0'
                    or record['toolInfo']['name'] != 'rust-analyzer'):
                raise ValueError('unsupported LSIF producer or encoding')
            root = PurePosixPath(unquote(urlsplit(record['projectRoot']).path))
            data['lsif_tool'] = record['toolInfo']
        elif label == 'document':
            if not root:
                raise ValueError('missing LSIF metadata')
            path = PurePosixPath(unquote(urlsplit(record['uri']).path))
            current = str(path.relative_to(root)) if path.is_relative_to(root) else None
            if current in paths:
                docs[record['id']] = current
        elif label == 'range' and current in paths:
            key = (current, record['start']['line'] + 1, record['start']['character'])
            if key in declarations or key in calls:
                positions[record['id']] = key
        elif label == 'item' and record.get('document') in docs:
            kind = record.get('property')
            for identifier in record['inVs']:
                key = positions.get(identifier)
                if not key or key[0] != docs[record['document']]:
                    continue
                if kind == 'definitions' and key in declarations:
                    definitions[record['outV']].add(declarations[key])
                elif kind == 'references' and key in calls:
                    references[key].add(record['outV'])
    if not root:
        raise ValueError('empty LSIF')
    for key, groups in references.items():
        candidates = set().union(*(definitions[group] for group in groups))
        if len(groups) == len(candidates) == 1:
            resolve(calls[key], candidates.pop(), 'rust_analyzer_reference')
    data['lsif_files'] = sorted(set(docs.values()))


def kotlin_references(data, source):
    """K2 IR offsets and Kotlin PSI offsets count UTF-16 code units."""
    declarations = defaultdict(list)
    for i, fn in enumerate(data['functions']):
        declarations[fn['path'], fn['name']].append(i)
    calls = {(data['functions'][c['caller']]['path'], c['offset']): c for c in data['calls']}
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
            events.append(dict(kind='unmatched_ir_call', path=path, start=start,
                               end=end, operands=[], **scope))
            continue
        # Retain failed joins too: a syntax index can omit recursive or implicit calls.
        observed[path, start].append((end, dest, targets, result, suspend, offsets, scope))
    if not files or not files <= set(data['sources']):
        raise ValueError('K2 input outside tracked source set')
    for (path, start), observations in observed.items():
        end, dest, targets, result, suspend, offsets, scope = observations[0]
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
        if (conflict or path not in files or dest not in files
                or call is None or len(observations) != 1 or len(targets) != 1):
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
                    argument_offsets=offsets, **scope)
    data.update(ir_events=events, k2_files=sorted(files))


def cargo_profile(metadata):
    root = PurePosixPath(metadata['workspace_root'])
    features = {n['id']: n['features'] for n in metadata['resolve']['nodes']}
    return [{'name': p['name'], 'features': sorted(features.get(p['id'], [])),
             'dependencies': sorted({d['name'] for d in p['dependencies']}),
             'targets': [str(PurePosixPath(t['src_path']).relative_to(root)) for t in p['targets']]}
            for p in metadata['packages'] if p['id'] in metadata['workspace_members']]


def apply(graph, manifest, expected_profile):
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
    listings = []
    for name in sorted(files):
        path = manifest.parent / name
        if path.is_symlink() or not path.is_file() or digest(path) != files[name]:
            raise ValueError('compiler input digest mismatch: ' + name)
        with path.open('rb') as stream:
            if name == 'host.lsif':
                rust_references(graph['rust'], stream)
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
