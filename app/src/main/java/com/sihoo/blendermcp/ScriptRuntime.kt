package com.sihoo.blendermcp

import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.json.JSONArray

/** Runs only inside ScriptSandboxService. The caller validates the output before any scene mutation. */
internal object ScriptRuntime {
    const val MAX_CODE_BYTES = ScriptLimits.CODE_BYTES
    const val MAX_RESULT_BYTES = ScriptResultTransfer.MAX_BYTES
    suspend fun execute(source: String, snapshot: String = "[]"): String = executeSources(listOf(source), snapshot, false)
    suspend fun executeSources(sources: List<String>, snapshot: String, batch: Boolean, meshLimit: Int = ScriptLimits.MESHES, runtimeHeap: Long = ScriptLimits.QUICKJS, resultLimit: Int = ScriptLimits.RESULT, geometry: RunGeometryLimits = RunGeometryLimits()): String {
        require(sources.size in 1..ScriptLimits.BATCH && sources.all { it.isNotEmpty() } && sources.sumOf { it.toByteArray(Charsets.UTF_8).size } <= MAX_CODE_BYTES) { "code_too_large" }
        val runtime = QuickJs.create(Dispatchers.Default)
        try {
            require(meshLimit in 1..ScriptLimits.MESHES && runtimeHeap in 16L * ScriptLimits.MIB..ScriptLimits.QUICKJS && resultLimit in 1..ScriptLimits.RESULT)
            runtime.memoryLimit = runtimeHeap
            runtime.maxStackSize = 256L * 1024
            val code = """
                (function() {
                  'use strict';
                  const changes = [];
                  const objects = JSON.parse(${JSONObject.quote(snapshot)});
                  for (const o of objects) if (!o.material) o.material={baseColor:[0.35,0.65,0.9,1],metallic:0,roughness:0.7,emissive:[0,0,0]};
                  const defaultMaterial=()=>({baseColor:[0.35,0.65,0.9,1],metallic:0,roughness:0.7,emissive:[0,0,0]});
                  const materials=new Map(objects.map(o=>[o.id,o.material]));
                  let nextHandle = 0;
                  let reported = null;
                  let scriptIndex = 0;
                  const reports = [];
                  const isBatch = $batch;
                  const limitError = (limit, current, maximum, fn) => {
                    const e=new Error(limit); e.name='LimitError'; e.limit={limit,current,maximum,function:fn}; throw e;
                  };
                  const push = c => {
                    if (changes.length >= ${geometry.changes}) limitError('change_limit',changes.length+1,${geometry.changes},({mesh:'mesh',transform:'setTransform',material:'setMaterial',parent:'setParent',visible:'setVisible',rename:'rename',delete:'delete'})[c.op]);
                    changes.push(c);
                  };
                  let totalVertices = 0, totalIndices = 0;
                  const invalidMesh = (code, objectIndex, vertexIndex, indexIndex) => {
                    const e=new Error(code); e.name='ValidationError';
                    e.location={object_index:objectIndex,vertex_index:vertexIndex,index_index:indexIndex}; throw e;
                  };
                  const describe = (e, index, source) => {
                    let kind='unknown', message='Script failed', stack='';
                    try { if (e && typeof e.name === 'string' && /^(SyntaxError|TypeError|ReferenceError|RangeError|Error|InternalError)$/.test(e.name)) kind=e.name; } catch (_) {}
                    try { if (e && e.name === 'ValidationError') kind='ValidationError'; if(e && e.name==='LimitError') kind='LimitError'; } catch (_) {}
                    try { message = typeof e === 'string' ? 'Script threw a string' : (e && typeof e.message === 'string' ? e.message : 'Script failed'); } catch (_) {}
                    try { stack = e && typeof e.stack === 'string' ? e.stack : ''; } catch (_) {}
                    if (source) message=message.split(source).join('[redacted]');
                    message=message.replace(/Bearer\s+[A-Za-z0-9._~-]+/ig,'Bearer [redacted]')
                      .replace(/(token|secret|password|api[_-]?key)\s*[:=]\s*[^\s,;]+/ig,'$1=[redacted]')
                      .replace(/https?:\/\/\S+/ig,'[url]')
                      .replace(/(?:[A-Za-z]:)?\/(?:[^\s/:]+\/)+[^\s/:]*/g,'[path]')
                      .replace(/\b(?:[a-f0-9]{32,}|[A-Za-z0-9_-]{48,})\b/ig,'[redacted]')
                      .replace(/[\r\n\t]/g,' ').slice(0,240);
                    const position=stack.match(/(?:anonymous|<eval>)[^\n]*?:(\d+)(?::(\d+))?(?:\)?$)/m);
                    let location={}; try { if (kind==='ValidationError' && e.location) location=e.location; } catch (_) {}
                    if (kind==='LimitError') {
                      const l=e.limit || {}; return {kind,limit:l.limit,current:l.current,maximum:l.maximum,function:l.function,script_index:index};
                    }
                    if (kind==='ValidationError') {
                      const allowed=['invalid_mesh_shape','mesh_limit','mesh_vertex_limit','invalid_vertex','invalid_index','invalid_material_fields','invalid_material_baseColor','invalid_material_metallic','invalid_material_roughness','invalid_material_emissive'];
                      message=allowed.includes(message) ? message : 'invalid_mesh';
                    } else message=kind==='unknown' ? 'Script failed' : 'JavaScript '+kind;
                    return {kind, message: message || 'Script failed', script_index:index,
                      line:position ? Number(position[1]) : null, column:position && position[2] ? Number(position[2]) : null,
                      stack_frames:stack ? Math.min(16, stack.split('\n').length) : null,
                      object_index:location.object_index ?? null, vertex_index:location.vertex_index ?? null,
                      index_index:location.index_index ?? null};
                  };
                  const project = (o, fields) => {
                    if (fields === undefined) return o;
                    if (!Array.isArray(fields) || fields.length === 0 || fields.some(k => typeof k !== "string" || !["id","name","primitive","parentId","visible","position","rotation","scale","material","groupId","meshId","vertexCount","indexCount"].includes(k))) throw TypeError("invalid fields");
                    const v = {}; for (const k of fields) if (Object.prototype.hasOwnProperty.call(o,k)) v[k]=o[k]; return v;
                  };
                  // Packed float64 coordinates and uint32 indices, little endian. The JSON envelope carries base64, not numeric JSON arrays.
                  const packMesh = (v,f) => {
                    const bytes=new Uint8Array(v.length*24+f.length*4), dv=new DataView(bytes.buffer);
                    let at=0;
                    for (const p of v) for(let d=0;d<3;d++,at+=8) dv.setFloat64(at,p[d],true);
                    for (const n of f) {dv.setUint32(at,n,true);at+=4;}
                    const alphabet='ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/', parts=[];
                    for(let i=0;i<bytes.length;){
                      const end=Math.min(bytes.length,i+12288), block=[];
                      while(i<end){const a=bytes[i++],hasB=i<bytes.length,b=hasB?bytes[i++]:0,hasC=i<bytes.length,c=hasC?bytes[i++]:0;
                        block.push(alphabet[a>>2]+alphabet[((a&3)<<4)|(b>>4)]+(hasB?alphabet[((b&15)<<2)|(c>>6)]:'=')+(hasC?alphabet[c&63]:'='));
                      }
                      parts.push(block.join(''));
                    }
                    return {vertex_count:v.length,index_count:f.length,data:parts.join('')};
                  };
                  const model = Object.freeze({
                    output: function(value) { reported = value; },
                    list: function(fields) { return JSON.parse(JSON.stringify(fields === undefined ? objects : objects.map(o=>project(o,fields)))); },
                    get: function(id, fields) { const o = objects.find(x => x.id === id); return o ? JSON.parse(JSON.stringify(project(o,fields))) : null; },
                    setTransform: function(id, transform) { push({op:'transform', id, transform}); if (isBatch) { const o=objects.find(x=>x.id===id); if(o) Object.assign(o,transform); } },
                    setMaterial: function(id, patch) {
                      if(patch===null || typeof patch!=='object' || Array.isArray(patch) || !Object.keys(patch).length || Object.keys(patch).some(k=>!['baseColor','metallic','roughness','emissive'].includes(k))) invalidMesh('invalid_material_fields',changes.length);
                      const valid=(x,max)=>typeof x==='number' && Number.isFinite(x) && x>=0 && x<=max;
                      const vector=(x,n,max)=>Array.isArray(x)&&x.length===n&&Array.from(x).every(v=>valid(v,max));
                      for(const k of Object.keys(patch)) if(!(k==='baseColor'?vector(patch[k],4,1):k==='emissive'?vector(patch[k],3,100):valid(patch[k],1))) invalidMesh('invalid_material_'+k,changes.length);
                      const material=Object.assign({},materials.get(id)||defaultMaterial(),patch);
                      push({op:'material', id, material}); materials.set(id,material);
                      if(isBatch) { const o=objects.find(x=>x.id===id); if(o) o.material=material; }
                    },
                    setParent: function(id, parentId) { if (typeof id !== 'string' || !(parentId === null || typeof parentId === 'string')) throw TypeError('invalid parent'); push({op:'parent', id, parentId}); if(isBatch) { const o=objects.find(x=>x.id===id); if(o) o.parentId=parentId; } },
                    setVisible: function(id, visible) { if (typeof id !== 'string' || typeof visible !== 'boolean') throw TypeError('invalid visibility'); push({op:'visible', id, visible}); if(isBatch) { const o=objects.find(x=>x.id===id); if(o) o.visible=visible; } },
                    rename: function(id, name) { push({op:'rename', id, name}); if(isBatch) { const o=objects.find(x=>x.id===id); if(o) o.name=name; } },
                    delete: function(id) { push({op:'delete', id}); if(isBatch) { const i=objects.findIndex(x=>x.id===id); if(i>=0) objects.splice(i,1); } },
                    mesh: function(name, vertices, indices, options) {
                      const objectIndex=nextHandle;
                      if (nextHandle >= $meshLimit) limitError('mesh_count_limit',nextHandle+1,$meshLimit,'mesh');
                      if(Array.isArray(vertices) && vertices.length && typeof vertices[0]==='number') {
                        if(vertices.length%3)invalidMesh('invalid_vertex',objectIndex,Math.floor(vertices.length/3));
                        if(totalVertices+vertices.length/3>${geometry.vertices})limitError('vertex_limit',totalVertices+vertices.length/3,${geometry.vertices},'mesh');
                        const v=[];for(let i=0;i<vertices.length;i+=3)v.push([vertices[i],vertices[i+1],vertices[i+2]]);vertices=v;
                      }
                      if (typeof name !== 'string' || !name.trim() || name.length>60 ||
                          !Array.isArray(vertices) || vertices.length<3 || !Array.isArray(indices) || indices.length<3 || indices.length%3)
                        invalidMesh('invalid_mesh_shape', objectIndex);
                      if (totalVertices+vertices.length>${geometry.vertices}) limitError('vertex_limit',totalVertices+vertices.length,${geometry.vertices},'mesh');
                      if (totalIndices+indices.length>${geometry.indices}) limitError('index_limit',totalIndices+indices.length,${geometry.indices},'mesh');
                      for(let v=0;v<vertices.length;v++) {
                        const p=vertices[v];
                        if(!Array.isArray(p) || p.length!==3 || Array.from(p).some(n=>typeof n!=='number' || !Number.isFinite(n) || Math.abs(n)>1000000))
                          invalidMesh('invalid_vertex',objectIndex,v);
                      }
                      for(let j=0;j<indices.length;j++) {
                        const n=indices[j];
                        if(typeof n!=='number' || !Number.isInteger(n) || n<0 || n>=vertices.length)
                          invalidMesh('invalid_index',objectIndex,null,j);
                      }
                      if (options !== undefined && (options === null || typeof options !== 'object' || Array.isArray(options) ||
                          Object.keys(options).some(k => k !== 'origin') || !['keep','center'].includes(options.origin)))
                        throw TypeError('invalid mesh origin options');
                      const center = [0,0,0];
                      if (options && options.origin === 'center') {
                        const lo=vertices[0].slice(), hi=vertices[0].slice();
                        for (const p of vertices) for (let d=0;d<3;d++) {
                          lo[d]=Math.min(lo[d],p[d]); hi[d]=Math.max(hi[d],p[d]);
                        }
                        for (let d=0;d<3;d++) center[d]=(lo[d]+hi[d])/2;
                        vertices=vertices.map(p=>p.map((n,d)=>n-center[d]));
                      }
                      const id = '~' + nextHandle;
                      const entry = {op:'mesh', id, name};
                      if (vertices.length>=4096 || indices.length>=12288) entry.packed=packMesh(vertices,indices); else Object.assign(entry,{vertices,indices});
                      if (options && options.origin === 'center') entry.position=center;
                      if (isBatch) { entry.group = scriptIndex; objects.push({id, name, primitive:'MESH', vertexCount:vertices.length,indexCount:indices.length,parentId:null, visible:true, position:center, rotation:[0,0,0], scale:[1,1,1], material:{baseColor:[0.35,0.65,0.9,1], metallic:0, roughness:0.7, emissive:[0,0,0]}}); }
                      push(entry);
                      materials.set(id,defaultMaterial());
                      nextHandle++; totalVertices+=vertices.length; totalIndices+=indices.length;
                      return id;
                    }
                  });
                  const sources = JSON.parse(${JSONObject.quote(JSONArray(sources).toString())});
                  for (scriptIndex=0; scriptIndex<sources.length; scriptIndex++) {
                    reported = null;
                    try { new Function('model', sources[scriptIndex])(model); }
                    catch (e) { return JSON.stringify({__script_error:describe(e,scriptIndex,sources[scriptIndex])}); }
                    reports.push(reported);
                  }
                  return JSON.stringify({changes, output: isBatch ? reports : reports[0]});
                })()
            """.trimIndent()
            val output = runtime.evaluate<String>(code)
            val resultBytes = output.toByteArray(Charsets.UTF_8).size
            if (resultBytes > resultLimit) throw ScriptResultSizeException(resultBytes, resultLimit)
            if (output.startsWith("{\"__script_error\":")) {
                val error = JSONObject(output).getJSONObject("__script_error")
                if (error.optString("kind") == "LimitError") throw ScriptLimitException.fromJson(error, meshLimit, geometry)
                throw ScriptReportedException(ScriptSafety.fromRuntimeJson(error))
            }
            return output
        } finally { runtime.close() }
    }
}
