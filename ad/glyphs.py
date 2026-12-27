# blender --background --factory-startup --python-exit-code 1 --python glyphs.py -- <font.ttf> <outdir>
# One chamfered 3D mesh per letter, 1 unit = 1 em, lying in the XY plane, depth along +Z from 0.
import bpy, sys, os
font, out = sys.argv[sys.argv.index('--') + 1:]
CHARS = "abcdefghijklmnopqrstuvwxyz0123456789$/.,?"
f = bpy.data.fonts.load(font)
for ch in CHARS:
    for o in list(bpy.data.objects): bpy.data.objects.remove(o)
    c = bpy.data.curves.new('t', 'FONT'); c.body = ch; c.font = f; c.size = 1.0
    c.resolution_u = 5; c.extrude = 0.10; c.bevel_depth = 0.012; c.bevel_resolution = 0; c.offset = -0.012
    o = bpy.data.objects.new('t', c); bpy.context.collection.objects.link(o)
    bpy.context.view_layer.objects.active = o; o.select_set(True)
    bpy.ops.object.convert(target='MESH')
    m = o.data
    z = min(v.co.z for v in m.vertices)
    for v in m.vertices: v.co.z -= z
    bpy.ops.wm.obj_export(filepath=os.path.join(out, f"{ord(ch):03d}.obj"), export_selected_objects=True, export_materials=False,
        export_triangulated_mesh=True, export_uv=False, export_normals=True, forward_axis='Y', up_axis='Z')
    print('glyph', ch, len(m.polygons), max(v.co.y for v in m.vertices), max(v.co.x for v in m.vertices))
