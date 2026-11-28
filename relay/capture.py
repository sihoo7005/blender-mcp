"""Bounded JPEG assembly for one authenticated device request."""
import base64
import binascii
import hashlib

MAX_BYTES = 262144
CHUNK_BYTES = 12288
MAX_CHUNKS = 22
MAX_DIMENSION = 640


def jpeg_dimensions(data, max_dimension=MAX_DIMENSION):
    if len(data) < 4 or data[:2] != b'\xff\xd8' or data[-2:] != b'\xff\xd9':
        raise ValueError('invalid_image')
    i = 2
    while i + 3 < len(data):
        if data[i] != 0xff:
            raise ValueError('invalid_image')
        while i < len(data) and data[i] == 0xff:
            i += 1
        if i >= len(data):
            break
        marker = data[i]; i += 1
        if marker in (0xd8, 0xd9, 0x01) or 0xd0 <= marker <= 0xd7:
            continue
        if i + 2 > len(data):
            break
        size = int.from_bytes(data[i:i+2], 'big')
        if size < 2 or i + size > len(data):
            raise ValueError('invalid_image')
        if marker in (0xc0, 0xc1, 0xc2):
            if size < 8:
                raise ValueError('invalid_image')
            height = int.from_bytes(data[i+3:i+5], 'big')
            width = int.from_bytes(data[i+5:i+7], 'big')
            if not (1 <= width <= max_dimension and 1 <= height <= max_dimension):
                raise ValueError('invalid_dimensions')
            return width, height
        if marker == 0xda:
            break
        i += size
    raise ValueError('invalid_image')


class CaptureBuffer:
    def __init__(self, max_dimension=MAX_DIMENSION, max_bytes=MAX_BYTES):
        if not 1 <= max_dimension <= 2048 or not 1 <= max_bytes <= 2097152: raise ValueError("invalid_capture_budget")
        self.max_dimension=max_dimension; self.max_bytes=max_bytes; self.max_chunks=(max_bytes+CHUNK_BYTES-1)//CHUNK_BYTES
        self.data = bytearray()
        self.next_seq = 0

    def append(self, frame):
        if set(frame) != {'id', 'kind', 'seq', 'data'} or type(frame['seq']) is not int or frame['seq'] != self.next_seq:
            raise ValueError('invalid_chunk_order')
        if self.next_seq >= self.max_chunks or not isinstance(frame['data'], str) or len(frame['data']) > 16384:
            raise ValueError('invalid_chunk')
        try:
            part = base64.b64decode(frame['data'], validate=True)
        except (ValueError, binascii.Error):
            raise ValueError('invalid_chunk') from None
        if not part or len(part) > CHUNK_BYTES or len(self.data) + len(part) > self.max_bytes:
            raise ValueError('capture_too_large')
        self.data.extend(part)
        self.next_seq += 1

    def finish(self, reply):
        meta = reply.get('result')
        if not isinstance(meta, dict) or set(meta) != {'mime', 'chunks', 'size', 'sha256'}:
            raise ValueError('invalid_capture_result')
        if meta['mime'] != 'image/jpeg' or type(meta['chunks']) is not int or meta['chunks'] != self.next_seq or not 1 <= self.next_seq <= self.max_chunks:
            raise ValueError('invalid_capture_result')
        if type(meta['size']) is not int or meta['size'] != len(self.data) or not isinstance(meta['sha256'], str) or hashlib.sha256(self.data).hexdigest() != meta['sha256']:
            raise ValueError('invalid_capture_result')
        jpeg_dimensions(self.data,self.max_dimension)
        return bytes(self.data)
