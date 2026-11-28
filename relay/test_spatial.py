import unittest
import spatial

class SpatialTest(unittest.TestCase):
    def test_request_validation(self):
        with self.assertRaises(ValueError):
            spatial.request("bounds", {"object_id":"bad/id"}, None)
        with self.assertRaises(ValueError):
            spatial.request("spatial_search", {"min":[1,0,0],"max":[0,1,1]}, 25)
        with self.assertRaises(ValueError):
            spatial.request("spatial_search", {"min":[0,0,False],"max":[1,1,1]}, 25)
        p=spatial.request("spatial_search", {"min":[0,0,0],"max":[1,1,1]}, 5)
        self.assertEqual((p["offset"],p["limit"],p["visible_only"]),(0,5,True))
    def test_bounds_response(self):
        b={"min":[0,0,0],"max":[1,2,3],"size":[1,2,3]}
        p={"object_id":"a"}
        self.assertTrue(spatial.response("bounds",p,dict(p,local=b,world=b)))
        self.assertFalse(spatial.response("bounds",p,dict(p,local=b,world=dict(b,size=[1,2,4]))))
    def test_search_empty_page_advances(self):
        p=spatial.request("spatial_search", {"min":[0,0,0],"max":[1,1,1]}, 5)
        d={"items":[],"scanned":5,"candidate_count":10,"next_offset":5}
        self.assertTrue(spatial.response("spatial_search",p,d))
        self.assertFalse(spatial.response("spatial_search",p,dict(d,next_offset=None)))
    def test_no_mesh_collision_claim(self):
        p={"object_a":"a","object_b":"b"}
        d=dict(p,origin_distance=1.0,bounds_distance=0,bounds_intersect=True,mesh_intersection_verified=False)
        self.assertTrue(spatial.response("distance",p,d))
        self.assertFalse(spatial.response("distance",p,dict(d,mesh_intersection_verified=True)))
