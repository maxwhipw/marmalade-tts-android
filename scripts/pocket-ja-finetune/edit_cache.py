"""Q1 graph edit: make the KV-cache length axis symbolic (weights untouched).

flow_lm_main: the cache axis (dim 2 of state_{0,3,6,9,12,15} / out_state_*) is
only ever indexed through `step` (ScatterND at [step, step+T), attention over
Slice[0:step+T]). No op depends on the declared 1000, so a declared-shape edit
is enough.

mimi_decoder: the decoder transformer is a ring buffer and the export baked
`capacity = 1000` into 6 Constants per layer (Mod by 1000 x2, `- 1000`,
arange(1000) x2, full((1,1000), -1)). Those are rewritten to derive from
Shape(cache)[3]. The two *encoder* transformer caches (state_49/52) are pure
Identity passthroughs in the decoder graph; with a symbolic axis the app can
feed them as [2,1,8,0,64] (zero bytes) instead of 4 MB each per call.

usage: edit_cache.py main <in> <out> | mimi <in> <out>
"""
import sys

import numpy as np
import onnx
from onnx import helper, numpy_helper, TensorProto


def symbolic(vi, axis, name="cache_len"):
    d = vi.type.tensor_type.shape.dim[axis]
    assert d.dim_value == 1000, (vi.name, d)
    d.ClearField("dim_value")
    d.dim_param = name


def fix_value_info(g):
    """Intermediate shapes that inherit the cache axis carry a stale 1000.
    Make those symbolic too (dropping ALL value_info also works, but changes
    ORT's optimizer path and so the float rounding; this keeps L=1000 runs
    bit-identical to the original file). The arange(1000) index constants
    (flow_lm Slice_* tables, 1-D) are left alone: they are sliced at
    [step, step+T) so they only cap the cache at 1000, which is fine."""
    for vi in g.value_info:
        dims = vi.type.tensor_type.shape.dim
        if len(dims) >= 4:
            for d in dims:
                if d.dim_value == 1000:
                    d.ClearField("dim_value")
                    d.dim_param = "cache_len"


def edit_main(src, dst):
    m = onnx.load(src)
    for vi in list(m.graph.input) + list(m.graph.output):
        dims = vi.type.tensor_type.shape.dim
        if len(dims) == 5 and dims[2].dim_value == 1000:
            symbolic(vi, 2)
    fix_value_info(m.graph)
    onnx.save(m, dst)


def edit_mimi(src, dst):
    m = onnx.load(src)
    g = m.graph
    caches = {"state_19": "/decoder_transformer/transformer/layers.0/self_attn/",
              "state_22": "/decoder_transformer/transformer/layers.1/self_attn/"}
    for vi in list(g.input) + list(g.output):
        dims = vi.type.tensor_type.shape.dim
        if len(dims) == 5 and dims[3].dim_value == 1000:
            symbolic(vi, 3)
    fix_value_info(g)

    new_nodes = []
    replaced = 0
    by_out = {n.output[0]: n for n in g.node if n.op_type == "Constant"}
    for state, pre in caches.items():
        cap = pre + "cap"
        new_nodes += [
            helper.make_node("Constant", [], [cap + "_ax0"], value=numpy_helper.from_array(np.array([0], np.int64))),
            helper.make_node("Shape", [state], [cap + "_shape"], start=3, end=4),  # [cap] (opset 15+)
            helper.make_node("Squeeze", [cap + "_shape", cap + "_ax0"], [cap]),     # scalar cap
            helper.make_node("Constant", [], [cap + "_zero"], value=numpy_helper.from_array(np.array(0, np.int64))),
            helper.make_node("Constant", [], [cap + "_one"], value=numpy_helper.from_array(np.array(1, np.int64))),
            helper.make_node("Range", [cap + "_zero", cap, cap + "_one"], [cap + "_arange"]),
            helper.make_node("Constant", [], [cap + "_m1"], value=numpy_helper.from_array(np.array([[-1]], np.int64))),
            helper.make_node("Constant", [], [cap + "_one1"], value=numpy_helper.from_array(np.array([1], np.int64))),
            helper.make_node("Concat", [cap + "_one1", cap + "_shape"], [cap + "_shape2"], axis=0),
            helper.make_node("Expand", [cap + "_m1", cap + "_shape2"], [cap + "_neg"]),
        ]
        remap = {pre + "Constant_18_output_0": cap, pre + "Constant_38_output_0": cap,
                 pre + "Constant_41_output_0": cap, pre + "Constant_39_output_0": cap + "_arange",
                 pre + "Constant_48_output_0": cap + "_arange", pre + "Constant_49_output_0": cap + "_neg"}
        for old, new in remap.items():
            c = numpy_helper.to_array(by_out[old].attribute[0].t)
            assert c.size in (1, 1000) and (c.size == 1 and c == 1000 or c.size == 1000), (old, c)
            for n in g.node:
                for k, i in enumerate(n.input):
                    if i == old:
                        n.input[k] = new
                        replaced += 1
            g.node.remove(by_out[old])
    # The Shape(start,end) form needs opset >= 15; the graph is opset 17.
    nodes = new_nodes + list(g.node)
    del g.node[:]
    g.node.extend(nodes)
    print("rewired", replaced, "constant uses")
    onnx.checker.check_model(m)
    onnx.save(m, dst)


if __name__ == "__main__":
    kind, src, dst = sys.argv[1:4]
    {"main": edit_main, "mimi": edit_mimi}[kind](src, dst)
    print("wrote", dst)
