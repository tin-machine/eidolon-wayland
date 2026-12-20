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
            # Reserve at least one token for the return type. A JVM class
            # name can itself be a Java modifier keyword.
            modifiers = set()
            for token in prefix[:-2]:
                if token not in ('public', 'protected', 'private', 'static', 'final',
                                 'synchronized', 'native', 'abstract', 'strictfp', 'default'):
                    break
                modifiers.add(token)
            if name not in ('<init>', '<clinit>'):
                name = ''.join(plain).lstrip().split(' ', len(modifiers)+1)[-1]
                if not name:
                    raise ValueError('unsupported method header')
            current = dict(name=name, descriptor=descriptor, calls=[], listing_line=number,
                           static=header == 'static {};' or 'static' in modifiers)
            methods.append(current)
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
