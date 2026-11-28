import base64
import hashlib
import unittest

from relay.chunk_transfer import ChunkTransfer, TransferRegistry


class ChunkTransferTest(unittest.TestCase):
    def transfer(self, data):
        return ChunkTransfer(len(data), hashlib.sha256(data).hexdigest(), max_size=65536, chunk_size=16)

    def test_utf8_split_and_integrity(self):
        data = ('메시🙂' * 3000).encode()
        transfer = self.transfer(data)
        for seq, i in enumerate(range(0, len(data), 16)):
            transfer.append(seq, base64.b64encode(data[i:i+16]).decode())
        self.assertEqual(data.decode(), transfer.finish().decode())
        self.assertTrue(transfer.closed)
        self.assertEqual(len(transfer.data), 0)

    def test_order_duplicate_missing_and_corruption_fail_closed(self):
        for chunks in ((1,), (0, 0), ()):
            transfer = self.transfer(b'abc')
            with self.assertRaises(ValueError):
                for seq in chunks:
                    transfer.append(seq, base64.b64encode(b'a').decode())
                transfer.finish()
            self.assertTrue(transfer.closed)
            self.assertEqual(len(transfer.data), 0)
        transfer = self.transfer(b'abc')
        transfer.append(0, base64.b64encode(b'xyz').decode())
        with self.assertRaisesRegex(ValueError, 'invalid_integrity'):
            transfer.finish()
        self.assertTrue(transfer.closed)

    def test_invalid_size_and_chunk(self):
        with self.assertRaises(ValueError):
            ChunkTransfer(65537, '0' * 64, max_size=65536, chunk_size=16)
        transfer = self.transfer(b'abc')
        with self.assertRaises(ValueError):
            transfer.append(0, '!!!!')
        self.assertTrue(transfer.closed)

    def test_binding_capacity_expiry_and_disconnect(self):
        now = [0.0]
        registry = TransferRegistry(max_transfer=10, max_reserved=10, chunk_size=5, ttl_seconds=5, clock=lambda: now[0])
        digest = hashlib.sha256(b'hello').hexdigest()
        registry.start('device1', 'request1', 5, digest)
        with self.assertRaisesRegex(ValueError, 'transfer_not_found'):
            registry.append('device2', 'request1', 0, 'aGVsbG8=')
        registry.start('device2', 'request2', 5, digest)
        with self.assertRaisesRegex(ValueError, 'capacity_exceeded'):
            registry.start('device3', 'request3', 5, digest)
        registry.disconnect('device2')
        registry.append('device1', 'request1', 0, 'aGVsbG8=')
        self.assertEqual(b'hello', registry.finish('device1', 'request1'))
        registry.start('device1', 'request4', 5, digest)
        now[0] = 5.0
        with self.assertRaisesRegex(ValueError, 'transfer_not_found'):
            registry.finish('device1', 'request4')
        self.assertFalse(registry.transfers)


if __name__ == '__main__':
    unittest.main()
