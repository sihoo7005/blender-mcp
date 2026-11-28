import base64
import hashlib
import unittest
from relay.capture import CaptureBuffer, jpeg_dimensions, MAX_BYTES

JPEG = b'\xff\xd8\xff\xc0\x00\x0b\x08\x00\x02\x00\x02\x01\x01\x11\x00\xff\xd9'

def frame(seq, data):
    return {'id':'test','kind':'capture_chunk','seq':seq,'data':base64.b64encode(data).decode()}

def end(data, count):
    return {'ok':True,'result':{'mime':'image/jpeg','chunks':count,'size':len(data),'sha256':hashlib.sha256(data).hexdigest()}}

class CaptureBufferTest(unittest.TestCase):
    def test_bounded_assembly_and_validation(self):
        result=CaptureBuffer(); result.append(frame(0,JPEG[:8])); result.append(frame(1,JPEG[8:]))
        self.assertEqual(result.finish(end(JPEG,2)), JPEG)
        self.assertEqual(jpeg_dimensions(JPEG),(2,2))
        with self.assertRaises(ValueError): result.append(frame(1,b'a'))
        with self.assertRaises(ValueError): result.finish(end(JPEG+b'x',2))
        with self.assertRaises(ValueError): jpeg_dimensions(JPEG[:-2])
        with self.assertRaises(ValueError): CaptureBuffer().append({'id':'x','kind':'capture_chunk','seq':0,'data':'***'})
        result=CaptureBuffer()
        for i in range(21): result.append(frame(i,b'x'*12288))
        with self.assertRaises(ValueError): result.append(frame(21,b'x'*12288))
