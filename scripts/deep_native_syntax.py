"""Tree-sitter local facts only: no resolution across files or code execution."""
import re
from bisect import bisect_right

from deep_jvm import escape


class Positions:
    """Tree-sitter uses UTF-8 bytes, LSIF and Kotlin use UTF-16 code units."""

    def __init__(self, source):
        self.source = source
        self.starts = [0]
        self.units = [0]
        for line in source.split(b'\n'):
            self.starts.append(self.starts[-1] + len(line) + 1)
            self.units.append(self.units[-1] + len(line.decode().encode('utf-16-le')) // 2 + 1)

    def locate(self, byte):
        row = bisect_right(self.starts, byte) - 1
        col = len(self.source[self.starts[row]:byte].decode().encode('utf-16-le')) // 2
        return {'line': row + 1, 'column': col, 'offset': self.units[row] + col}


def callee(node):
    target = node.child_by_field_name('function')
    if target is None and node.named_children:
        target = node.named_children[0]
    if target and target.type == 'generic_function':
        target = target.child_by_field_name('function')
    if not target:
        return None
    if target.type == 'navigation_expression':
        target = target.named_children[-1]
    elif target.type == 'scoped_identifier':
        target = target.child_by_field_name('name')
    elif target.type == 'field_expression':
        target = target.child_by_field_name('field')
    if target and target.type in ('identifier', 'field_identifier'):
        return target
    return None


# This is a syntax profile for the two observed bridge entries, not a macro expander.
STATUS_METHODS = {
    'Java_io_github_tinmachine_eidolon_NativeBridge_nativeDestroy': 'destroy',
    'Java_io_github_tinmachine_eidolon_NativeBridge_nativeRequestStop': 'request_stop',
}
_STATUS_RULE = b'''macro_rules! status_entry {
    ($name:ident, $method:ident) => {
        #[unsafe(no_mangle)]
        pub extern "system" fn $name<'a>(
            mut env: EnvUnowned<'a>, _: JClass<'a>, handle: jlong,
        ) -> jint {
            env.with_env(|_| -> jni::errors::Result<i32> { Ok(global().$method(handle) as i32) })
                .resolve_with::<BridgePolicy, _>(|| handle)
        }
    };
}'''


def _rule_tokens(text):
    # Preserve identifier boundaries, the ABI literal and joint punctuation.
    return re.findall(rb'''"system"|'a\b|\w+|::|=>|->|\|\||\S''', text)


def _attributed(node):
    previous = node.prev_named_sibling
    while previous and previous.type in ('line_comment', 'block_comment'):
        previous = previous.prev_named_sibling
    return previous is not None and previous.type == 'attribute_item'


def _status_definition(root):
    definitions = [c for c in root.named_children if c.type == 'macro_definition'
                   and (name := c.child_by_field_name('name')) is not None
                   and name.text in (b'status_entry', b'r#status_entry')]
    if root.has_error or len(definitions) != 1:
        return None
    rule = definitions[0]
    if not _attributed(rule) and _rule_tokens(rule.text) == _rule_tokens(_STATUS_RULE):
        return rule
    return None


def _status_entry(node, rule, path, positions, result):
    prefix = re.match(rb'status_entry\s*!\s*\(\s*(Java_\w+)\b', node.text)
    if not prefix:
        return
    name = prefix[1].decode()
    if name not in STATUS_METHODS:
        return
    location = positions.locate(node.start_byte + prefix.start(1))
    statement = node.parent if node.parent.type == 'expression_statement' else node
    args = re.fullmatch(rb'status_entry\s*!\s*\(\s*Java_\w+\s*,\s*(\w+)\s*\)', node.text)
    if (rule is None or rule.end_byte > node.start_byte or statement.parent.type != 'source_file'
            or _attributed(statement) or not args or args[1].decode() != STATUS_METHODS[name]):
        result.setdefault('unresolved_exports', []).append(dict(
            name=name, path=path, reason='unsupported_status_entry', **location))
        return
    result['functions'].append(dict(
        name=name, path=path, byte=node.start_byte, **location,
        start=positions.locate(node.start_byte)['offset'],
        end=positions.locate(node.end_byte)['offset'], partial_file=False,
        macro='status_entry', macro_definition_line=rule.start_point.row + 1,
        macro_method=STATUS_METHODS[name], candidate_only=True,
        export={'parameters': ['EnvUnowned', 'JClass', 'jlong'], 'return': 'jint'}))


def _direct_pointer(node, ptr):
    # An identifier can refer to a local binding, not the same-named file function.
    if ptr is None or ptr.type != 'identifier':
        return None
    scope = node
    while scope and scope.type != 'function_item':
        if scope.type in ('closure_expression', 'async_block'):
            return None
        scope = scope.parent
    if not scope or scope.parent.type != 'source_file':
        return None
    stack = [scope]
    while stack:
        part = stack.pop()
        if part.type == 'identifier' and part != ptr and part.text == ptr.text:
            return None
        stack.extend(part.named_children)
    return ptr.text.decode()


def literal_arguments(node, operation):
    """Only direct string literals and an inline NativeMethod array; never eval Rust."""
    function = node.child_by_field_name('function')
    if not function or function.type != 'field_expression':
        return []
    arguments = node.child_by_field_name('arguments')
    args = arguments.named_children if arguments else []
    if not args or args[0].type != 'string_literal':
        return []
    owner = args[0].text.decode()[1:-1]
    if not re.fullmatch(r'[A-Za-z0-9_$/]+', owner):
        return []
    if operation == 'call_static_method' and len(args) == 4:
        if args[1].type == args[2].type == 'string_literal':
            return [dict(owner=owner, name=args[1].text.decode()[1:-1],
                         descriptor=args[2].text.decode()[1:-1])]
    if (operation != 'register_native_methods' or len(args) != 2
            or args[1].type != 'reference_expression'):
        return []
    array = args[1].child_by_field_name('value')
    if not array or array.type != 'array_expression':
        return []
    rows = []
    for entry in array.named_children:
        if entry.type != 'struct_expression':
            continue
        if entry.child_by_field_name('name').text not in (b'NativeMethod', b'jni::NativeMethod'):
            continue
        fields = {}
        for field in entry.child_by_field_name('body').named_children:
            if field.type == 'field_initializer':
                fields[field.child_by_field_name('field').text.decode()] = field.child_by_field_name('value')
        if not {'name', 'sig'} <= fields.keys():
            continue
        # A shorthand fn_ptr is opaque, but the literal registration key
        # must still veto competing static exports and other registrations.
        ptr = fields.get('fn_ptr')
        while ptr is not None and ptr.type == 'type_cast_expression':
            ptr = ptr.child_by_field_name('value')
        name = re.fullmatch(rb'"(\w+)"(?:\.into\(\))?', fields['name'].text)
        sig = re.fullmatch(rb'"([\w/;$\[()]+)"(?:\.into\(\))?', fields['sig'].text)
        if name and sig:
            # Keep the registration identity even when the pointer is opaque.
            # It can veto a competing static edge but cannot become a callback.
            rows.append(dict(owner=owner, name=name[1].decode(), descriptor=sig[1].decode(),
                             implementation=_direct_pointer(node, ptr)))
    return rows


def rust_export(node, registered=False):
    # Only recognize the simple exported wrappers used in this project.
    if registered and node.parent.type != 'source_file':
        return None
    modifiers = next((c for c in node.named_children if c.type == 'function_modifiers'), None)
    if not modifiers or not re.fullmatch(rb'(?:unsafe\s+)?extern\s+"(?:system|C)"', modifiers.text):
        return None
    previous = node.prev_named_sibling
    while not registered and previous and previous.type == 'attribute_item':
        if re.sub(rb'\s+', b'', previous.text) in (b'#[unsafe(no_mangle)]', b'#[no_mangle]'):
            break
        previous = previous.prev_named_sibling
    else:
        if not registered:
            return None
    types = []
    for parameter in node.child_by_field_name('parameters').named_children:
        if parameter.type in ('line_comment', 'block_comment'):
            continue
        kind = parameter.child_by_field_name('type')
        if not kind:
            return None
        types.append(kind.text.decode().split('<')[0])
    result = node.child_by_field_name('return_type')
    return {'parameters': types, 'return': result.text.decode().split('<')[0] if result else '()'}


def _trait_member(node):
    """Record the enclosing syntax, not a resolved trait or receiver type."""
    owner = node.parent.parent if node.parent else None
    if not owner or owner.type not in ('trait_item', 'impl_item'):
        return None
    implementation = owner.type == 'impl_item'
    trait = owner.child_by_field_name('trait' if implementation else 'name')
    if trait is None:
        return None

    def simple(part):
        if part and re.fullmatch(rb'(?:::)?\w+(?:::\w+)*', part.text):
            return part.text.decode()
        return None

    role = ('implementation' if implementation else
            'required' if node.type == 'function_signature_item' else 'default')
    return dict(role=role, trait=simple(trait), line=owner.start_point.row + 1,
                self_type=simple(owner.child_by_field_name('type')) if implementation else None,
                candidate_only=True)


def declaration(node, path, positions, package):
    name = node.child_by_field_name('name')
    if not name or name.has_error:
        return None
    item = dict(name=name.text.decode(), path=path, byte=node.start_byte,
                start=positions.locate(node.start_byte)['offset'],
                end=positions.locate(node.end_byte)['offset'], **positions.locate(name.start_byte))
    if node.type in ('function_item', 'function_signature_item'):
        previous = node.prev_named_sibling
        while previous and previous.type in ('attribute_item', 'line_comment', 'block_comment'):
            if (previous.type == 'attribute_item'
                    and re.sub(rb'\s+', b'', previous.text) == b'#[test]'):
                item['test_marker'] = '#[test]'
                break
            previous = previous.prev_named_sibling
        member = _trait_member(node)
        if member:
            item['trait_member'] = member
        elif node.type == 'function_signature_item':
            # Foreign function declarations are not trait methods or local bodies.
            return None
        if name.text.startswith(b'Java_'):
            item['export'] = rust_export(node) if node.type == 'function_item' else None
            # An unsupported attributed declaration may still export this symbol.
            if item['export'] is None and _attributed(node):
                item['export_unknown'] = True
        elif (abi := rust_export(node, registered=True)):
            item['extern_abi'] = abi
        return item
    parent = node.parent.parent if node.parent else None
    modifiers = next((c for c in node.named_children if c.type == 'modifiers'), None)
    if modifiers and any(c.text in (b'@Test', b'@kotlin.test.Test', b'@org.junit.Test')
                         for c in modifiers.named_children):
        item['test_marker'] = '@Test'
    external = bool(modifiers and any(
        c.type == 'function_modifier' and c.text == b'external' for c in modifiers.named_children))
    if external:
        item['external'] = True
    is_static = bool(modifiers and any(c.text == b'@JvmStatic' for c in modifiers.named_children))
    if (package and parent and parent.type == 'object_declaration' and modifiers
            and parent.parent.type == 'source_file' and (is_static or external)):
        cls = parent.child_by_field_name('name')
        if cls and b'@JvmName' not in modifiers.text:
            owner = package + '/' + cls.text.decode().strip('`')
            parameters = next(c for c in node.named_children if c.type == 'function_value_parameters')
            types = [c.named_children[-1].text.decode() for c in parameters.named_children
                     if c.type == 'parameter']
            result = next((c.text.decode() for c in node.named_children
                           if c.start_byte > parameters.end_byte and c.type.endswith('type')), 'Unit')
            item['kotlin_types'] = types + [result]
            item.update(jvm_owner=owner, jvm_static=is_static)
            if any(c.text == b'suspend' for c in modifiers.children):
                item['suspend'] = True
            if external:
                item['jni_name'] = 'Java_' + escape(owner) + '_' + escape(item['name'].strip('`'))
    return item


def analyze(parser, path, source):
    root = parser.parse(source).root_node
    positions = Positions(source)
    package = next((child.text.decode().split()[-1].rstrip(';').replace('.', '/')
                    for child in root.named_children if child.type == 'package_header'), None)
    result = {'functions': [], 'calls': [], 'failures': [], 'boundaries': []}
    status_rule = _status_definition(root) if path.endswith('.rs') else None
    stack = [(root, None, False)]
    while stack:
        node, owner, nested = stack.pop()
        if node.type in ('function_item', 'function_signature_item', 'function_declaration'):
            owner = None
            nested = False
            if not node.has_error:
                item = declaration(node, path, positions, package)
                if item is not None:
                    item['partial_file'] = root.has_error
                    owner = len(result['functions'])
                    result['functions'].append(item)
        elif node.type == 'macro_invocation' and path.endswith('.rs'):
            _status_entry(node, status_rule, path, positions, result)
        elif node.type == 'attribute_item' and path.endswith('.rs'):
            alias = re.fullmatch(
                rb'#\s*\[\s*(?:unsafe\s*\(\s*)?export_name\s*=\s*'
                rb'(?:"(?P<plain>Java_\w+)"|r(?P<hashes>#*)"(?P<raw>Java_\w+)"(?P=hashes))'
                rb'\s*\)?\s*\]', node.text)
            if alias:
                result.setdefault('unresolved_exports', []).append(dict(
                    name=(alias['plain'] or alias['raw']).decode(), path=path,
                    reason='unsupported_export_alias',
                    **positions.locate(node.start_byte)))
        elif node.type in ('lambda_literal', 'closure_expression', 'async_block'):
            nested = True
        elif node.type == 'call_expression' and owner is not None and not node.has_error:
            target = callee(node)
            if target:
                name = target.text.decode()
                result['calls'].append(dict(caller=owner, spelling=name, nested=nested,
                                            **positions.locate(target.start_byte)))
                if path.endswith('.kt'):
                    # An enclosing IR operator can share the selector's start.
                    result['calls'][-1]['syntax_end'] = positions.locate(node.end_byte)['offset']
                    # A direct statement or initializer is not the left operand
                    # of a larger expression sharing this call's start.
                    if (node.parent.type in ('block', 'statements', 'property_declaration',
                                             'function_body')
                            and node.parent.start_byte < node.start_byte):
                        result['calls'][-1]['standalone_call'] = True
                if name in ('register_native_methods', 'RegisterNatives', 'call_method',
                            'call_static_method', 'GetMethodID', 'GetStaticMethodID'):
                    entries = literal_arguments(node, name) if path.endswith('.rs') else []
                    for entry in entries or [{}]:
                        result['boundaries'].append(dict(path=path, line=target.start_point.row + 1,
                                                        caller=owner, operation=name,
                                                        resolution='dynamic_unknown', **entry))
        stack.extend((c, owner, nested) for c in reversed(node.named_children))
    if root.has_error:
        node = root
        while not (node.is_error or node.is_missing):
            child = next((c for c in node.children if c.has_error or c.is_missing), None)
            if child is None:
                break
            node = child
        result['failures'].append(dict(path=path, line=node.start_point.row + 1, type=node.type))
    return result
