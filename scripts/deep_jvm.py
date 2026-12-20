"""Read one javap -p -s -c listing. No builds or class loading."""
import hashlib
import json
import re
import sys


def escape(name):
    result = []
    for char in name:
        if char.isascii() and char.isalnum():
            result.append(char)
        elif char in '/_;[':
            result.append(dict(zip('/_;[', ('_', '_1', '_2', '_3')))[char])
        else:
            encoded = char.encode('utf-16-be')
            result.extend('_0' + encoded[i:i+2].hex() for i in range(0, len(encoded), 2))
    return ''.join(result)


def _is_constructor(header, owner):
    declaration = header.rsplit('(', 1)[0].strip()
    declaration = re.sub(r'^(?:public|protected|private)\s+', '', declaration)
    if declaration.startswith('<'):
        depth = 0
        end = None
        for index, char in enumerate(declaration):
            if char == '<':
                depth += 1
            elif char == '>':
                depth -= 1
                if depth == 0:
                    end = index + 1
                    break
        if end is None:
            return False
        declaration = declaration[end:].strip()
    return declaration == owner.replace('/', '.')


def _type_parameters(text):
    """Read only a leading generic declaration, not applied type arguments."""
    if not text.startswith('<'):
        return set()
    depth, names, token = 0, set(), []
    for char in text[1:]:
        if not depth and char in ',>':
            part = ''.join(token).strip().split()
            if part:
                names.add(part[0])
            if char == '>':
                return names
            token.clear()
        elif char == '<':
            depth += 1
        elif char == '>':
            depth -= 1
        elif not depth:
            token.append(char)
    return set()


def extract(data):
    owner = header = current = None
    methods = []
    unknown = []
    for number, line in enumerate(data.decode().splitlines(), 1):
        if line.endswith('{') and not line.startswith(' '):
            match = re.search(r'\b(?:class|interface|enum) ([^\s<{]+)', line)
            if not match or owner:
                raise ValueError('expected one JVM class')
            owner = match[1].replace('.', '/')
            class_types = _type_parameters(line[match.end():])
        elif re.match(r'^  \S', line):
            header = line.strip()
            current = None
        elif line.startswith('    descriptor: ('):
            if not owner or not header:
                raise ValueError('missing class or method header')
            descriptor = line.split('descriptor: ', 1)[1]
            declaration = header.rsplit('(', 1)[0]
            # Spaces in generic type arguments are part of the type.
            depth = 0
            plain = []
            for char in declaration:
                if char == '<':
                    if not depth and plain and plain[-1] == ' ':
                        plain.pop()
                    depth += 1
                elif char == '>':
                    depth -= 1
                elif not depth:
                    plain.append(char)
            prefix = ''.join(plain).split()
            name = prefix[-1]
            if header == 'static {};':
                name = '<clinit>'
            elif _is_constructor(header, owner):
                name = '<init>'
            modifiers = set()
            ambiguous = False
            if name not in ('<init>', '<clinit>'):
                remaining = ''.join(plain).lstrip()
                # Match the return type before treating another token as a modifier.
                # JVM class names can themselves be modifier keywords.
                result = descriptor.rpartition(')')[2]
                element = result.lstrip('[')
                suffix = '[]' * (len(result) - len(element))
                if element.startswith('L') and element.endswith(';'):
                    expected = element[1:-1].replace('/', '.') + suffix
                else:
                    primitives = {'V': 'void', 'I': 'int', 'Z': 'boolean', 'B': 'byte',
                                  'S': 'short', 'C': 'char', 'J': 'long', 'D': 'double', 'F': 'float'}
                    if element not in primitives:
                        raise ValueError('unsupported method descriptor')
                    expected = primitives[element] + suffix
                keywords = {'public', 'protected', 'private', 'static', 'final',
                            'synchronized', 'native', 'abstract', 'strictfp', 'default'}
                # A generic method declaration fixes the end of its modifiers.
                before, _, _ = declaration.partition('<')
                method_types = set()
                if before.endswith(' ') or not before:
                    method_types = _type_parameters(declaration[len(before):])
                types = class_types | method_types
                choices = []
                consumed = set()
                while remaining:
                    token, _, tail = remaining.partition(' ')
                    # javap can mix binary and source notation for nested types.
                    matches = (len(token) == len(expected) and all(
                        a == b or (a == '.' and b == '$') for a, b in zip(token, expected)))
                    variable = (element.startswith('L') and token.endswith(suffix)
                                and token.removesuffix(suffix) in types)
                    if tail and (matches or variable) and (
                            not method_types or len(consumed) == len(before.split())):
                        choices.append((consumed.copy(), tail))
                    if token not in keywords or token in consumed:
                        break
                    consumed.add(token)
                    remaining = tail
                if not choices:
                    raise ValueError('unsupported method header')
                modifiers, name = choices[0]
                ambiguous = len(choices) > 1
            current = dict(name=name, descriptor=descriptor, calls=[], listing_line=number,
                           static=header == 'static {};' or 'static' in modifiers)
            methods.append(current)
            if ambiguous:
                current.update(name=None, ambiguous_header=header)
                if any('native' in flags for flags, _ in choices):
                    current['jni_candidates'] = []
                continue
            if 'native' in modifiers:
                short = 'Java_' + escape(owner) + '_' + escape(name)
                args = descriptor[1:descriptor.index(')')]
                if any(re.search(r'(?:^|/)[0-3]', item) for item in (owner, name, args)):
                    current['jni_candidates'] = []
                    continue
                current['jni_candidates'] = [short, short + '__' + escape(args)]
        elif re.match(r'\s+\d+: invoke', line):
            match = re.fullmatch(
                r'\s+(\d+): (invoke\w+)\s+.*// (?:InterfaceMethod|Method) (.+):(\(.+)', line)
            if not match or current is None:
                unknown.append(number)
                continue
            cls, _, name = match[3].rpartition('.')
            current['calls'].append(dict(offset=int(match[1]), opcode=match[2],
                                         owner=(cls or owner).strip('"'), name=name.strip('"'),
                                         descriptor=match[4]))
    if not owner:
        raise ValueError('no class declaration')
    return dict(owner=owner, methods=methods, unsupported_invocations=unknown,
                listing_sha256=hashlib.sha256(data).hexdigest(),
                profile='javap-symbolic-references-v1')


if __name__ == '__main__':
    print(json.dumps(extract(sys.stdin.buffer.read())))
