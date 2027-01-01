"""Tells what keeps closed screens in memory, from an Android heap dump.

Usage: heap-holders.py dump.hprof
Screens are BaseFragment objects whose isFinished is set, and activities whose mDestroyed is set. For each, the
shortest chain of references from a root is printed, weak and soft ones left out, by class and field names only: the
dump's texts are never read out. The object right before the first closed screen of each chain is then left out and the
search repeated, as several holders may keep the same screen.
"""
import mmap
import struct
import sys
from collections import Counter, deque

ROUNDS = 12
SIZES = {4: 1, 5: 2, 6: 4, 7: 8, 8: 1, 9: 2, 10: 4, 11: 8}
# Roots by the bytes after their object's id, and their names.
ROOTS = {0xff: (0, 'unknown'), 0x01: (-1, 'JNI global'), 0x02: (8, 'JNI local'), 0x03: (8, 'stack'), 0x04: (4, 'native stack'),
         0x05: (0, 'class'), 0x06: (4, 'thread block'), 0x07: (0, 'monitor'), 0x08: (8, 'thread'), 0x89: (0, 'interned text'),
         0x8a: (0, 'finalizing'), 0x8b: (0, 'debugger'), 0x8c: (0, 'cleanup'), 0x8d: (0, 'VM'), 0x8e: (8, 'JNI monitor')}


class Heap:
    def __init__(self, data):
        self.data = data
        start = data.find(b'\0') + 1
        self.wide, = struct.unpack_from('>I', data, start)
        if self.wide not in (4, 8):
            raise ValueError('identifiers of %d bytes' % self.wide)
        self.id_format = 'I' if self.wide == 4 else 'Q'
        self.names, self.class_names = {}, {}
        self.parents, self.fields, self.statics = {}, {}, {}
        self.objects, self.roots = {}, {}
        self.layouts = {}
        at = start + 12
        while at < len(data):
            tag, _, size = struct.unpack_from('>BII', data, at)
            at += 9
            if tag == 0x01:
                self.names[self.id(at)] = (at + self.wide, at + size)
            elif tag == 0x02:
                self.class_names[self.id(at + 4)] = self.id(at + 8 + self.wide)
            elif tag in (0x0c, 0x1c):
                self.segment(at, at + size)
            at += size

    def id(self, at):
        return int.from_bytes(self.data[at:at + self.wide], 'big')

    def size(self, kind):
        return self.wide if kind == 2 else SIZES[kind]

    def segment(self, at, end):
        data, wide = self.data, self.wide
        while at < end:
            tag = data[at]
            at += 1
            if tag in ROOTS:
                more, name = ROOTS[tag]
                self.roots.setdefault(self.id(at), name)
                at += wide + (wide if more < 0 else more)
            elif tag == 0x21:
                self.objects[self.id(at)] = (tag, self.id(at + wide + 4), at + 2 * wide + 8)
                at += 2 * wide + 8 + struct.unpack_from('>I', data, at + 2 * wide + 4)[0]
            elif tag == 0x22:
                count, = struct.unpack_from('>I', data, at + wide + 4)
                self.objects[self.id(at)] = (tag, self.id(at + wide + 8), at)
                at += 2 * wide + 8 + count * wide
            elif tag in (0x23, 0xc3):
                count, = struct.unpack_from('>I', data, at + wide + 4)
                at += wide + 9 + (count * SIZES[data[at + wide + 8]] if tag == 0x23 else 0)
            elif tag == 0x20:
                at = self.read_class(at)
            elif tag == 0xfe:
                at += 4 + wide
            else:
                raise ValueError('unknown heap record 0x%02x at %d' % (tag, at - 1))

    def read_class(self, at):
        data, wide = self.data, self.wide
        cls = self.id(at)
        self.parents[cls] = self.id(at + wide + 4)
        at += 7 * wide + 8
        count, = struct.unpack_from('>H', data, at)
        at += 2
        for _ in range(count):
            at += 3 + self.size(data[at + 2])
        count, = struct.unpack_from('>H', data, at)
        at += 2
        statics = []
        for _ in range(count):
            name, kind = self.id(at), data[at + wide]
            at += wide + 1
            if kind == 2:
                statics.append((name, self.id(at)))
            at += self.size(kind)
        self.statics[cls] = statics
        count, = struct.unpack_from('>H', data, at)
        at += 2
        self.fields[cls] = [(self.id(at + i * (wide + 1)), data[at + i * (wide + 1) + wide]) for i in range(count)]
        return at + count * (wide + 1)

    def text(self, name):
        place = self.names.get(name)
        return '?' if place is None else self.data[place[0]:place[1]].decode('utf-8', 'replace')

    def class_name(self, cls):
        return self.text(self.class_names.get(cls)).replace('/', '.')

    def layout(self, cls):
        """The object's own fields first, then its parents', each as (name, kind, offset)."""
        known = self.layouts.get(cls)
        if known is None:
            known, offset, one = [], 0, cls
            while one:
                for name, kind in self.fields.get(one, ()):
                    known.append((self.text(name), kind, offset))
                    offset += self.size(kind)
                one = self.parents.get(one, 0)
            self.layouts[cls] = known
        return known

    def is_a(self, cls, wanted):
        while cls:
            if cls in wanted:
                return True
            cls = self.parents.get(cls, 0)
        return False

    def flag(self, obj, name):
        _, cls, at = self.objects[obj]
        return any(field == name and kind == 4 and self.data[at + offset] for field, kind, offset in self.layout(cls))

    def links(self, obj, weak):
        """What the object holds, each with the field it holds it by."""
        statics = self.statics.get(obj)
        if statics is not None:
            for name, held in statics:
                yield 'static ' + self.text(name), held
            return
        found = self.objects.get(obj)
        if found is None:
            return
        tag, cls, at = found
        if tag == 0x21:
            skip_referent = self.is_a(cls, weak)
            for name, kind, offset in self.layout(cls):
                if kind == 2 and not (skip_referent and name == 'referent'):
                    yield name, self.id(at + offset)
        else:
            count, = struct.unpack_from('>I', self.data, at + self.wide + 4)
            start = at + 2 * self.wide + 8
            for i, held in enumerate(struct.unpack_from('>%d%s' % (count, self.id_format), self.data, start)):
                yield '[%d]' % i, held

    def label(self, obj):
        if obj in self.statics:
            return 'class ' + self.class_name(obj)
        return self.class_name(self.objects[obj][1]) if obj in self.objects else '?'


def chains(heap, targets, weak, left_out):
    """The shortest chain to each target, as [(holder, field), ...] down to the target."""
    came, queue, left = {}, deque(), set(targets)
    for root in heap.roots.keys() - left_out:
        # A class is reached through its loader anyway; taking it as a root keeps the chains short and named.
        came[root] = None
        queue.append(root)
    for cls in heap.statics:
        if cls not in came and cls not in left_out:
            came[cls] = None
            queue.append(cls)
    left.difference_update(came)
    while queue and left:
        obj = queue.popleft()
        for field, held in heap.links(obj, weak):
            if held and held not in came and held not in left_out \
                    and (held in heap.objects or held in heap.statics):
                came[held] = (obj, field)
                queue.append(held)
                left.discard(held)
    found = {}
    for target in targets:
        if target in came:
            chain, one = [], target
            while came[one] is not None:
                chain.append((came[one][0], came[one][1], one))
                one = came[one][0]
            found[target] = (one, chain[::-1])
    return found


def main(path):
    with open(path, 'rb') as file, mmap.mmap(file.fileno(), 0, access=mmap.ACCESS_READ) as data:
        report(Heap(data))


def report(heap):
    by_name = {heap.class_name(cls): cls for cls in heap.parents}
    weak = {by_name[name] for name in ('java.lang.ref.Reference',) if name in by_name}
    screens = {by_name[name] for name in ('org.telegram.ui.ActionBar.BaseFragment',) if name in by_name}
    activities = {by_name[name] for name in ('android.app.Activity',) if name in by_name}
    kinds = {cls: 'isFinished' if heap.is_a(cls, screens) else 'mDestroyed' if heap.is_a(cls, activities) else None
             for cls in heap.parents}
    alive, closed = Counter(), []
    for obj, (tag, cls, _) in heap.objects.items():
        if tag == 0x21 and kinds.get(cls):
            if heap.flag(obj, kinds[cls]):
                closed.append(obj)
            else:
                alive[heap.label(obj)] += 1
    print('objects %d, roots %d' % (len(heap.objects), len(heap.roots)))
    print('open screens:', dict(alive))
    print('closed screens in the dump:', dict(Counter(map(heap.label, closed))))
    left_out = set()
    for number in range(1, ROUNDS + 1):
        found = chains(heap, closed, weak, left_out)
        print('\n== Round %d: %d of them held ==' % (number, len(found)))
        if not found:
            break
        groups = {}
        for target, (root, chain) in found.items():
            lines = ['%s (%s)' % (heap.label(root), heap.roots.get(root, 'class'))]
            lines += ['  .%s -> %s' % (field, heap.label(held)) for _, field, held in chain]
            groups.setdefault('\n'.join(lines), []).append(target)
            # The first closed screen on the chain is the one truly held: the others hang on it.
            dead = set(closed)
            for holder, _, held in chain:
                if held in dead:
                    left_out.add(holder)
                    break
            if not chain:
                left_out.add(root)
        for lines, targets in sorted(groups.items(), key=lambda group: len(group[0])):
            print('\n%d x %s' % (len(targets), heap.label(targets[0])))
            print(lines)


if __name__ == '__main__':
    main(sys.argv[1])
