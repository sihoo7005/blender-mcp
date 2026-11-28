"""Bounded, ordered byte assembly; callers own authentication and lifetime."""

import base64
import binascii
import hashlib
import hmac
import re
import time


class ChunkTransfer:
    def __init__(self, size, digest, *, max_size, chunk_size):
        if type(size) is not int or not 0 < size <= max_size:
            raise ValueError('invalid_size')
        if not isinstance(digest, str) or not re.fullmatch(r'[a-f0-9]{64}', digest):
            raise ValueError('invalid_digest')
        if type(chunk_size) is not int or chunk_size <= 0:
            raise ValueError('invalid_chunk_size')
        self.size = size
        self.digest = digest
        self.chunk_size = chunk_size
        self.data = bytearray()
        self.sequence = 0
        self.closed = False

    def append(self, sequence, encoded):
        if self.closed:
            raise ValueError('closed')
        try:
            if type(sequence) is not int or sequence != self.sequence:
                raise ValueError('invalid_sequence')
            if not isinstance(encoded, str) or len(encoded) > 4 * ((self.chunk_size + 2) // 3):
                raise ValueError('invalid_chunk')
            try:
                part = base64.b64decode(encoded, validate=True)
            except (ValueError, binascii.Error):
                raise ValueError('invalid_chunk') from None
            if not part or len(part) > self.chunk_size or len(self.data) + len(part) > self.size:
                raise ValueError('invalid_chunk_size')
            self.data.extend(part)
            self.sequence += 1
        except ValueError:
            self.close()
            raise

    def finish(self):
        if self.closed:
            raise ValueError('closed')
        if len(self.data) != self.size or not hmac.compare_digest(hashlib.sha256(self.data).hexdigest(), self.digest):
            self.close()
            raise ValueError('invalid_integrity')
        result = bytes(self.data)
        self.close()
        return result

    def close(self):
        self.data.clear()
        self.closed = True


class TransferRegistry:
    def __init__(self, *, max_transfer, max_reserved, chunk_size, ttl_seconds, clock=time.monotonic):
        if min(max_transfer, max_reserved, chunk_size, ttl_seconds) <= 0:
            raise ValueError('invalid_limits')
        self.max_transfer, self.max_reserved = max_transfer, max_reserved
        self.chunk_size, self.ttl_seconds, self.clock = chunk_size, ttl_seconds, clock
        self.transfers = {}

    def expire(self):
        now = self.clock()
        for key, (deadline, transfer) in list(self.transfers.items()):
            if deadline <= now:
                transfer.close()
                del self.transfers[key]

    def start(self, device, request, size, digest):
        self.expire()
        if not all(isinstance(x, str) and re.fullmatch(r'[A-Za-z0-9_-]{1,64}', x) for x in (device, request)):
            raise ValueError('invalid_binding')
        key = (device, request)
        if key in self.transfers:
            raise ValueError('duplicate_transfer')
        transfer = ChunkTransfer(size, digest, max_size=self.max_transfer, chunk_size=self.chunk_size)
        if sum(item.size for _, item in self.transfers.values()) + size > self.max_reserved:
            raise ValueError('capacity_exceeded')
        self.transfers[key] = (self.clock() + self.ttl_seconds, transfer)

    def _get(self, device, request):
        self.expire()
        try:
            return self.transfers[(device, request)][1]
        except KeyError:
            raise ValueError('transfer_not_found') from None

    def append(self, device, request, sequence, encoded):
        transfer = self._get(device, request)
        try:
            transfer.append(sequence, encoded)
        except ValueError:
            del self.transfers[(device, request)]
            raise

    def finish(self, device, request):
        transfer = self._get(device, request)
        try:
            return transfer.finish()
        finally:
            del self.transfers[(device, request)]

    def disconnect(self, device):
        for key, (_, transfer) in list(self.transfers.items()):
            if key[0] == device:
                transfer.close()
                del self.transfers[key]
