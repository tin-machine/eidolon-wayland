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
            descriptor = line.split()[1]
            prefix = header.split('(')[0].split()
            name = prefix[-1]
            if header == 'static {};':
                name = '<clinit>'
            elif name == owner.replace('/', '.'):
                name = '<init>'
            current = dict(name=name, descriptor=descriptor, calls=[], listing_line=number)
            methods.append(current)
            if 'native' in prefix[:-1]:
                current['static'] = 'static' in prefix[:-1]
                short = 'Java_' + escape(owner) + '_' + escape(name)
                args = descriptor[1:descriptor.index(')')]
                current['jni_candidates'] = [short, short + '__' + escape(args)]
        elif re.match(r'\s+\d+: invoke', line):
            match = re.fullmatch(
                r'\s+(\d+): (invoke\w+)\s+.*// (?:InterfaceMethod|Method) ([^\s:]+):(\(\S+)', line)
            if not match or current is None:
                unknown.append(number)
                continue
            cls, _, name = match[3].rpartition('.')
            current['calls'].append(dict(offset=int(match[1]), opcode=match[2],
                                         owner=cls or owner, name=name.strip('"'),
                                         descriptor=match[4]))
    if not owner:
        raise ValueError('no class declaration')
    return dict(owner=owner, methods=methods, unsupported_invocations=unknown,
                listing_sha256=hashlib.sha256(data).hexdigest(),
                profile='javap-symbolic-references-v1')


if __name__ == '__main__':
    print(json.dumps(extract(sys.stdin.buffer.read())))
