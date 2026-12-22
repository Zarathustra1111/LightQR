"""Deliberately omit up to sixteen systematic rows per group on every pass."""
import random
import struct
import sys
from send_jpeg import MODES, Transfer, K, EXTRA

rng = random.Random(1234)


def write_int(n):
    sys.stdout.buffer.write(struct.pack('>I', n))


for block in MODES.values():
    sizes = [5, block-1, block, block+1, block*K, block*K+1, block*53+33, block*128+1]
    for n in sizes:
        t = Transfer(b'\xff\xd8\xff\xff\xd9' + rng.randbytes(n-5), block)
        for start in [0, 13, 38, 230]:
            packets = []
            for cycle in range(start, start+4):
                for i in range(t.total):
                    g, row = divmod(i, K+EXTRA)
                    if row >= min(16, t.count - g*K):
                        packets.append(t.packet(i, cycle))
            rng.shuffle(packets)
            write_int(len(packets))
            for p in packets:
                write_int(len(p))
                sys.stdout.buffer.write(p)
write_int(0)
