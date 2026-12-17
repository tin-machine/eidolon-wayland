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


def literal_arguments(node, operation):
    """Only direct string literals and an inline NativeMethod array; never eval Rust."""
    arguments = node.child_by_field_name('arguments')
    args = arguments.named_children if arguments else []
    if not args or args[0].type != 'string_literal':
        return []
    owner = args[0].text.decode()[1:-1]
    if not re.fullmatch(r'[A-Za-z0-9_$/]+', owner):
        return []
    if operation == 'call_static_method' and len(args) >= 3:
        if args[1].type == args[2].type == 'string_literal':
            return [dict(owner=owner, name=args[1].text.decode()[1:-1],
                         descriptor=args[2].text.decode()[1:-1])]
    if operation != 'register_native_methods' or len(args) != 2:
        return []
    array = args[1].child_by_field_name('value')
    if not array or array.type != 'array_expression':
        return []
    rows = []
    for entry in array.named_children:
        if entry.type != 'struct_expression':
            continue
        if entry.child_by_field_name('name').text.split(b'::')[-1] != b'NativeMethod':
            continue
        fields = {}
        for field in entry.child_by_field_name('body').named_children:
            if field.type == 'field_initializer':
                fields[field.child_by_field_name('field').text.decode()] = field.child_by_field_name('value')
        if not {'name', 'sig', 'fn_ptr'} <= fields.keys():
            continue
        ptr = fields['fn_ptr']
        while ptr.type == 'type_cast_expression':
            ptr = ptr.child_by_field_name('value')
        name = re.fullmatch(rb'"(\w+)"(?:\.into\(\))?', fields['name'].text)
        sig = re.fullmatch(rb'"([\w/;$\[()]+)"(?:\.into\(\))?', fields['sig'].text)
        if ptr.type == 'identifier' and name and sig:
            rows.append(dict(owner=owner, name=name[1].decode(), descriptor=sig[1].decode(),
                             implementation=ptr.text.decode()))
    return rows


def rust_export(node, registered=False):
    # Only recognize the simple exported wrappers used in this project.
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


def declaration(node, path, positions, package):
    name = node.child_by_field_name('name')
    if not name or name.has_error:
        return None
    item = dict(name=name.text.decode(), path=path, byte=node.start_byte,
                start=positions.locate(node.start_byte)['offset'],
                end=positions.locate(node.end_byte)['offset'], **positions.locate(name.start_byte))
    if node.type == 'function_item':
        if name.text.startswith(b'Java_'):
            item['export'] = rust_export(node)
        elif (abi := rust_export(node, registered=True)):
            item['extern_abi'] = abi
        return item
    parent = node.parent.parent if node.parent else None
    modifiers = next((c for c in node.named_children if c.type == 'modifiers'), None)
    if (package and parent and parent.type == 'object_declaration' and modifiers
            and parent.parent.type == 'source_file'
            and (b'@JvmStatic' in modifiers.text or any(
                c.type == 'function_modifier' and c.text == b'external' for c in modifiers.named_children))):
        cls = parent.child_by_field_name('name')
        if cls and b'@JvmName' not in modifiers.text:
            owner = package + '/' + cls.text.decode().strip('`')
            parameters = next(c for c in node.named_children if c.type == 'function_value_parameters')
            types = [c.named_children[-1].text.decode() for c in parameters.named_children
                     if c.type == 'parameter']
            result = next((c.text.decode() for c in node.named_children
                           if c.start_byte > parameters.end_byte and c.type.endswith('type')), 'Unit')
            item['kotlin_types'] = types + [result]
            item.update(jvm_owner=owner, jvm_static=b'@JvmStatic' in modifiers.text)
            if any(c.type == 'function_modifier' and c.text == b'external'
                   for c in modifiers.named_children):
                item['jni_name'] = 'Java_' + escape(owner) + '_' + escape(item['name'].strip('`'))
    return item


def analyze(parser, path, source):
    root = parser.parse(source).root_node
    positions = Positions(source)
    package = next((child.text.decode().split()[-1].rstrip(';').replace('.', '/')
                    for child in root.named_children if child.type == 'package_header'), None)
    result = {'functions': [], 'calls': [], 'failures': [], 'boundaries': []}
    stack = [(root, None, False)]
    while stack:
        node, owner, nested = stack.pop()
        if node.type in ('function_item', 'function_declaration'):
            owner = None
            nested = False
            if not node.has_error:
                item = declaration(node, path, positions, package)
                if item is not None:
                    item['partial_file'] = root.has_error
                    owner = len(result['functions'])
                    result['functions'].append(item)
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
