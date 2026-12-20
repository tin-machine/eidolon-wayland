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


def _blank_comments(node):
    """Blank Rust comment nodes without joining tokens or moving byte offsets."""
    text = node.text
    if b'/*' not in text and b'//' not in text:
        return text
    clean = bytearray(text)
    pending = [node]
    while pending:
        part = pending.pop()
        if part.type in ('line_comment', 'block_comment'):
            start = part.start_byte - node.start_byte
            end = part.end_byte - node.start_byte
            clean[start:end] = b' ' * (end - start)
        else:
            pending.extend(part.named_children)
    return bytes(clean)


def _status_entry(node, rule, path, positions, result):
    if not node.text.startswith((b'status_entry', b'r#status_entry')):
        return
    text = _blank_comments(node)
    # All three delimiters can invoke the same rule. Retain competing
    # symbols, but only the parenthesized form passes the argument check.
    prefix = re.match(rb'(?:r#)?status_entry\s*!\s*(?:\(|\[|\{)\s*((?:r#)?Java_\w+)\b', text)
    if not prefix:
        return
    name = prefix[1].removeprefix(b'r#').decode()
    # A long spelling can veto the short export, but is not a supported expansion.
    if name.removesuffix('__J') not in STATUS_METHODS:
        return
    location = positions.locate(node.start_byte + prefix.start(1))
    statement = node.parent if node.parent.type == 'expression_statement' else node
    args = re.fullmatch(rb'\s*,\s*(?:r#)?(\w+)\s*\)', text[prefix.end():])
    if (name not in STATUS_METHODS or rule is None or rule.end_byte > node.start_byte
            or statement.parent.type != 'source_file'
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


def _visible_bindings(scope, child, offset):
    """Yield binding patterns visible at the registration, not value references."""
    condition = None
    if scope.type == 'block':
        for item in scope.named_children:
            if item.type == 'let_declaration' and item.end_byte <= offset:
                yield item.child_by_field_name('pattern')
            elif item.type in ('function_item', 'const_item', 'static_item'):
                # Block items are visible even before their declaration.
                yield item.child_by_field_name('name')
            elif item.type == 'use_declaration':
                yield item.child_by_field_name('argument')
    elif scope.type == 'function_item':
        generics = scope.child_by_field_name('type_parameters')
        if generics is not None:
            for param in generics.named_children:
                if param.type == 'const_parameter':
                    yield param.child_by_field_name('name')
        for param in scope.child_by_field_name('parameters').named_children:
            if param.type == 'parameter':
                yield param.child_by_field_name('pattern')
    elif scope.type == 'for_expression' and child == scope.child_by_field_name('body'):
        yield scope.child_by_field_name('pattern')
    elif scope.type == 'match_arm':
        pattern = scope.child_by_field_name('pattern')
        yield pattern
        if pattern is not None:
            condition = pattern.child_by_field_name('condition')
    elif (scope.type in ('if_expression', 'while_expression')
          and child != scope.child_by_field_name('alternative')):
        condition = scope.child_by_field_name('condition')
    if condition is not None:
        terms = condition.named_children if condition.type == 'let_chain' else [condition]
        for term in terms:
            if term.type == 'let_condition' and term.end_byte <= offset:
                yield term.child_by_field_name('pattern')


def _direct_pointer(node, ptr):
    # An identifier can refer to a local binding, not the same-named file function.
    if ptr is None or ptr.type != 'identifier':
        return None
    scope = node
    stack = []
    while scope.type != 'function_item':
        child, scope = scope, scope.parent
        if scope is None or scope.type in ('closure_expression', 'async_block'):
            return None
        stack.extend(_visible_bindings(scope, child, ptr.start_byte))
    if scope.parent.type != 'source_file':
        return None
    identifier = ptr.text.removeprefix(b'r#')
    while stack:
        part = stack.pop()
        if part is None:
            return None
        if (part.type in ('identifier', 'shorthand_field_identifier')
                and part.text.removeprefix(b'r#') == identifier):
            return None
        if part.type == 'use_as_clause':
            stack.append(part.child_by_field_name('alias'))
        elif part.type == 'scoped_use_list':
            stack.append(part.child_by_field_name('list'))
        elif part.type == 'scoped_identifier':
            if part.parent.type in ('use_declaration', 'use_list'):
                stack.append(part.child_by_field_name('name'))
        elif part.type not in ('range_pattern', 'use_wildcard'):
            # Constructor paths and match guards are not binding patterns.
            stack.extend(c for c in part.named_children
                         if c != part.child_by_field_name('type')
                         and c != part.child_by_field_name('condition'))
    return ptr.text.decode()


def _native_method_type(name):
    if name is None:
        return False
    if name.type in ('scoped_type_identifier', 'scoped_identifier'):
        path = name.child_by_field_name('path')
        if path is None or path.text.removeprefix(b'r#') != b'jni':
            return False
        name = name.child_by_field_name('name')
    return (name is not None and name.type in ('type_identifier', 'identifier')
            and name.text.removeprefix(b'r#') == b'NativeMethod')


def _jni_literal(node, pattern, *, into=False):
    # Accept only direct literals, with matching raw delimiters. Do not
    # interpret escapes, evaluate expressions or relax the key alphabet.
    suffix = rb'(?:\s*\.\s*into\s*\(\s*\))?' if into else b''
    match = re.fullmatch(
        rb'(?:"(?P<plain>[^"]+)"|r(?P<hashes>#*)"(?P<raw>[^"]+)"(?P=hashes))' + suffix,
        _blank_comments(node))
    if not match:
        return None
    value = match['plain'] or match['raw']
    return value.decode() if re.fullmatch(pattern, value) else None


def literal_arguments(node, operation):
    """Only direct string literals and an inline NativeMethod array; never eval Rust."""
    function = node.child_by_field_name('function')
    if not function or function.type != 'field_expression':
        return []
    arguments = node.child_by_field_name('arguments')
    if not arguments:
        return []
    args = [c for c in arguments.named_children
            if c.type not in ('line_comment', 'block_comment')]
    if not args or args[0].type not in ('string_literal', 'raw_string_literal'):
        return []
    owner = _jni_literal(args[0], rb'[A-Za-z0-9_$/]+')
    if not owner:
        return []
    if operation == 'call_static_method' and len(args) == 4:
        name = _jni_literal(args[1], rb'[^./;\[<>\\\x00-\x1f\x7f]+')
        sig = _jni_literal(args[2], rb'[\w/;$\[()]+')
        if name and sig:
            return [dict(owner=owner, name=name, descriptor=sig)]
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
        if not _native_method_type(entry.child_by_field_name('name')):
            continue
        fields = {}
        for field in entry.child_by_field_name('body').named_children:
            if field.type == 'field_initializer':
                key = field.child_by_field_name('field').text.removeprefix(b'r#').decode()
                fields[key] = field.child_by_field_name('value')
        if not {'name', 'sig'} <= fields.keys():
            continue
        # A shorthand fn_ptr is opaque, but the literal registration key
        # must still veto competing static exports and other registrations.
        ptr = fields.get('fn_ptr')
        while ptr is not None and ptr.type == 'type_cast_expression':
            ptr = ptr.child_by_field_name('value')
        name = _jni_literal(fields['name'], rb'\w+', into=True)
        sig = _jni_literal(fields['sig'], rb'[\w/;$\[()]+', into=True)
        if name and sig:
            # Keep the registration identity even when the pointer is opaque.
            # It can veto a competing static edge but cannot become a callback.
            rows.append(dict(owner=owner, name=name, descriptor=sig,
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


def _has_vararg(parameters):
    # The grammar can place parameter modifiers beside or inside a parameter.
    pending = list(parameters.children)
    while pending:
        part = pending.pop()
        if part.type == 'vararg':
            return True
        if part.type in ('parameter', 'parameter_modifiers', 'parameter_modifier', 'modifiers'):
            pending.extend(part.children)
    return False


def _is_jvm_name(annotation):
    if annotation.type != 'annotation':
        return False
    # Inspect only the annotation's type, never names in its arguments.
    pending = list(reversed(annotation.named_children))
    while pending:
        part = pending.pop()
        if part.type in ('constructor_invocation', 'unescaped_annotation'):
            pending.extend(reversed(part.named_children))
        elif part.type == 'user_type':
            tokens = []
            components = [part]
            while components:
                component = components.pop()
                if component.type in ('line_comment', 'block_comment', 'multiline_comment'):
                    continue
                if component.type in ('identifier', 'simple_identifier') or not component.children:
                    tokens.append(component.text.strip(b'`'))
                else:
                    components.extend(reversed(component.children))
            if tokens in ([b'JvmName'], [b'kotlin', b'.', b'jvm', b'.', b'JvmName']):
                return True
    return False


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
        if name.text.removeprefix(b'r#').startswith(b'Java_'):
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
        if cls and (not external or b'@JvmName' not in modifiers.text):
            owner = package + '/' + cls.text.decode().strip('`')
            parameters = next(c for c in node.named_children if c.type == 'function_value_parameters')
            types = [c.named_children[-1].text.decode() for c in parameters.named_children
                     if c.type == 'parameter']
            result = next((c.text.decode() for c in node.named_children
                           if c.start_byte > parameters.end_byte and c.type.endswith('type')), None)
            item['kotlin_types'] = types + [result if result is not None else 'Unit']
            item.update(jvm_owner=owner, jvm_static=is_static)
            if any(c.text == b'suspend' for c in modifiers.children):
                item['suspend'] = True
            if external:
                item['jni_name'] = 'Java_' + escape(owner) + '_' + escape(item['name'].strip('`'))
            else:
                if any(c.text == b'internal' for c in modifiers.named_children):
                    item['callback_shape_unknown'] = 'unsupported_callback_internal_jvm_name'
                # Only a plain function prefix excludes a hidden extension receiver.
                previous = name.prev_sibling
                while previous and previous.type in ('line_comment', 'block_comment', 'multiline_comment'):
                    previous = previous.prev_sibling
                body = next((c for c in node.named_children if c.type == 'function_body'), None)
                if previous is not None and previous.type == '.':
                    item['callback_extension'] = True
                if any(_is_jvm_name(c) for c in modifiers.named_children):
                    item['callback_shape_unknown'] = 'unsupported_callback_jvm_name'
                elif previous is None or previous.type not in ('fun', 'type_parameters'):
                    item['callback_shape_unknown'] = 'unsupported_callback_receiver'
                elif _has_vararg(parameters):
                    item['callback_shape_unknown'] = 'unsupported_callback_vararg'
                elif body is None:
                    item['callback_shape_unknown'] = 'callback_body_missing'
                elif result is None and not body.text.startswith(b'{'):
                    item['callback_shape_unknown'] = 'callback_return_type_unobserved'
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
                rb'\s*\)?\s*\]', _blank_comments(node))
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
