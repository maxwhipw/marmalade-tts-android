"""Drop the exporter's Python stack traces from an ONNX model (#262).

torch's dynamo exporter records on every node the stack trace of the code that
made it (node metadata `pkg.torch.onnx.stack_trace`), and with it the
exporting machine's file paths. ONNX Runtime never reads them: removing them
leaves the graph and the weights as they were, and the outputs bit-identical.

usage: python strip_traces.py IN.onnx OUT.onnx   (onnx only, no torch)
"""

import sys

import onnx

KEY = "pkg.torch.onnx.stack_trace"


def strip(model):
    """Removes KEY from every node of the model (subgraphs and local functions included); returns how many."""
    removed = 0

    def graph(g):
        nonlocal removed
        for node in g.node:
            keep = [p for p in node.metadata_props if p.key != KEY]
            removed += len(node.metadata_props) - len(keep)
            del node.metadata_props[:]
            node.metadata_props.extend(keep)
            for a in node.attribute:
                if a.HasField("g"):
                    graph(a.g)
                for sub in a.graphs:
                    graph(sub)

    graph(model.graph)
    for f in model.functions:   # FunctionProto has nodes like a graph's
        graph(f)
    return removed


def main(src, dst):
    model = onnx.load(src)
    print(f"{src}: removed {strip(model)} stack traces")
    onnx.save_model(model, dst)
    onnx.checker.check_model(dst)
    if b"/home/" in open(dst, "rb").read():
        sys.exit(f"{dst} still holds a /home/ path: find where and strip it too")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2])
