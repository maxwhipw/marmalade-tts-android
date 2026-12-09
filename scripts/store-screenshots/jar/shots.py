"""#79 store shots: the mascot-3d jar at 2x (1600x1920), facing either way.
  blender -b --factory-startup --python src/shots.py -- speaking:R happy:L ...
R = turned toward the viewer's left (the lab's -18 deg), L = mirrored (+18 deg)."""
import math, os, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import build_jar as B

args = sys.argv[sys.argv.index("--") + 1:]
os.makedirs(B.RENDERS, exist_ok=True)
root, faces = B.build()
cam = B.stage()
B.hero_camera(cam)
for a in args:
    name, side = a.split(":")
    root.rotation_euler = (0, 0, math.radians(-18 if side == "R" else 18))
    B.show_face(faces, name)
    B.render(os.path.join(B.RENDERS, f"{name}-{side}.png"), 1600, 1920)
