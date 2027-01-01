#!/usr/bin/env python3
"""Compiles a wav2vec2 phoneme model for the NPU of the Snapdragon 8 Elite (SM8750).

Runs on a Linux PC (x86-64) with 16 GB of memory; takes several minutes per
length of audio. The phone only runs the result, `model.bin`, which holds one
graph per length on shared weights.

    pip install onnx==1.24.0 onnxruntime==1.28.0 onnxruntime-qnn==2.6.0 numpy==2.6.0

    # OpenPronounce/wav2vec2-base-phones-en, onnx/model.onnx (AGPL-3.0)
    python convert.py model.onnx out --outputs logits hidden20
    # onnx-community/wav2vec2-lv-60-espeak-cv-ft-ONNX, onnx/model_fp16.onnx (Apache 2.0)
    python convert.py model_fp16.onnx out --outputs logits

The QNN inside onnxruntime-qnn (2.50) must not be newer than the one in the app.
"""
import argparse
import pathlib
import time

import numpy as np
import onnx
import onnxruntime as ort
from onnx import TensorProto, helper, numpy_helper

RATE = 16_000


def to_float32(model):
    """A model in half floats that only casts back to float: one float type, and whole LayerNormalization nodes."""
    graph = model.graph
    for i, t in enumerate(graph.initializer):
        if t.data_type == TensorProto.FLOAT16:
            graph.initializer[i].CopyFrom(numpy_helper.from_array(numpy_helper.to_array(t).astype(np.float32), t.name))
    alias, nodes = {}, []
    for n in graph.node:
        for a in n.attribute:
            if a.type == onnx.AttributeProto.TENSOR and a.t.data_type == TensorProto.FLOAT16:
                a.t.CopyFrom(numpy_helper.from_array(numpy_helper.to_array(a.t).astype(np.float32), a.t.name))
        if n.op_type == "Cast" and n.attribute[0].i in (TensorProto.FLOAT, TensorProto.FLOAT16):
            alias[n.output[0]] = n.input[0]
        else:
            nodes.append(n)

    def source(name):
        while name in alias:
            name = alias[name]
        return name

    for n in nodes:
        for i, name in enumerate(n.input):
            n.input[i] = source(name)
    nodes += [helper.make_node("Identity", [source(o.name)], [o.name]) for o in graph.output if o.name in alias]
    nodes = fuse_layer_norms(nodes, {i.name: i for i in graph.initializer})
    del graph.node[:], graph.value_info[:], model.opset_import[:]
    graph.node.extend(nodes)
    model.opset_import.append(helper.make_opsetid("", 17))
    model.ir_version = 8
    return model


def fuse_layer_norms(nodes, initializers):
    made_by = {o: n for n in nodes for o in n.output}

    def value(name):
        if name in initializers:
            return numpy_helper.to_array(initializers[name])
        n = made_by.get(name)
        return numpy_helper.to_array(n.attribute[0].t) if n is not None and n.op_type == "Constant" else None

    def find(node, op):
        return next(made_by[i] for i in node.input if i in made_by and made_by[i].op_type == op)

    def constant(node):
        return next(i for i in node.input if value(i) is not None)

    fused, gone = {}, set()
    for add in nodes:
        if add.op_type != "Add":
            continue
        try:
            mul = find(add, "Mul")
            div = find(mul, "Div")
            sub, root = made_by[div.input[0]], made_by[div.input[1]]
            plus = made_by[root.input[0]]
            variance = find(plus, "ReduceMean")
            power, mean = made_by[variance.input[0]], made_by[sub.input[1]]
            if [x.op_type for x in (sub, root, power, mean)] != ["Sub", "Sqrt", "Pow", "ReduceMean"]:
                continue
            names = [sub.input[0], constant(mul), constant(add)]
        except (StopIteration, KeyError):
            continue
        gone |= {id(x) for x in (mul, div, sub, root, plus, variance, power, mean)}
        fused[id(add)] = helper.make_node("LayerNormalization", names, [add.output[0]], axis=-1, epsilon=1e-5)
    return [fused.get(id(n), n) for n in nodes if id(n) not in gone]


def fixed_length(source, samples, outputs, work):
    """The model for one length. The NPU has no dynamic shapes, and its memory is too small for the long 1D
    convolutions; as 2D ones with time as the height the compiler can cut them into pieces."""
    optimized, cut = work / f"{samples}_opt.onnx", work / f"{samples}_cut.onnx"
    options = ort.SessionOptions()
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC
    options.optimized_model_filepath = str(optimized)
    for name, size in {"samples": samples, "batch_size": 1, "sequence_length": samples}.items():
        options.add_free_dimension_override_by_name(name, size)
    ort.InferenceSession(str(source), options, providers=["CPUExecutionProvider"])
    onnx.utils.extract_model(str(optimized), str(cut), ["input_values"], outputs, check_model=False)
    model = onnx.load(cut)
    graph = model.graph
    initializers = {i.name: i for i in graph.initializer}
    nodes, axis = [], "time_axis"
    graph.initializer.append(numpy_helper.from_array(np.array([3], dtype=np.int64), axis))
    for n in graph.node:
        a = {x.name: helper.get_attribute_value(x) for x in n.attribute}
        # Those that read the sound. The one in groups, for positions, is fine as it is.
        if n.op_type != "Conv" or a.get("group", 1) != 1 or len(a["kernel_shape"]) != 1:
            nodes.append(n)
            continue
        weight, base = n.input[1] + "_2d", n.output[0]
        graph.initializer.append(numpy_helper.from_array(numpy_helper.to_array(initializers[n.input[1]])[..., None], weight))
        nodes += [
            helper.make_node("Unsqueeze", [n.input[0], axis], [base + "_in"]),
            helper.make_node("Conv", [base + "_in", weight, *n.input[2:]], [base + "_out"],
                             kernel_shape=[a["kernel_shape"][0], 1], strides=[a["strides"][0], 1]),
            helper.make_node("Squeeze", [base + "_out", axis], [base]),
        ]
    used = {i for n in nodes for i in n.input}
    kept = [i for i in graph.initializer if i.name in used]
    del graph.node[:], graph.initializer[:], graph.value_info[:]
    graph.node.extend(nodes)
    graph.initializer.extend(kept)
    graph.name = f"{graph.name}_{samples}"
    path = work / f"{samples}.onnx"
    onnx.save(model, path)
    optimized.unlink()
    cut.unlink()
    return path


def check(source, fixed, samples, outputs):
    x = np.random.default_rng(1).standard_normal((1, samples), np.float32)
    plain = ort.SessionOptions()
    plain.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
    a, b = (ort.InferenceSession(str(p), plain).run(outputs, {"input_values": x}) for p in (source, fixed))
    for name, p, q in zip(outputs, a, b):
        print(f"  {name} {q.shape}: differs from the original by at most {np.abs(p - q).max():.2g}", flush=True)
        assert np.abs(p - q).max() <= 1e-3 * np.abs(p).max()


def compile_all(models, out):
    import onnxruntime_qnn as qnn

    ort.register_execution_provider_library("QNN", qnn.get_library_path())
    device = [d for d in ort.get_ep_devices() if "QNN" in d.ep_name][:1]
    sessions = []
    for i, path in enumerate(models):
        options = ort.SessionOptions()
        settings = {
            "session.disable_cpu_ep_fallback": "1",
            "ep.context_enable": "1",
            "ep.context_embed_mode": "0",
            "ep.context_file_path": str(out / f"{path.stem}_ctx.onnx"),
        }
        if len(models) > 1:
            settings["ep.share_ep_contexts"] = "1"
        if i == len(models) - 1 and i > 0:
            settings["ep.stop_share_ep_contexts"] = "1"
        for name, value in settings.items():
            options.add_session_config_entry(name, value)
        options.add_provider_for_devices(device, {
            "backend_path": qnn.get_qnn_htp_path(),
            "soc_model": "69",  # SM8750
            "vtcm_mb": "8",
            "enable_htp_fp16_precision": "1",
            "htp_graph_finalization_optimization_mode": "3",
            "enable_htp_weight_sharing": "1" if len(models) > 1 else "0",
            "offload_graph_io_quantization": "0",
        })
        start = time.time()
        sessions.append(ort.InferenceSession(str(path), options))
        print(f"  {path.stem} samples compiled in {time.time() - start:.0f} s", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("model", type=pathlib.Path)
    parser.add_argument("out", type=pathlib.Path)
    parser.add_argument("--outputs", nargs="+", required=True)
    parser.add_argument("--seconds", nargs="+", type=int, default=[3, 5, 10, 15])
    args = parser.parse_args()
    args.out.mkdir(parents=True)
    source = args.model
    model = onnx.load(source)
    if any(t.data_type == TensorProto.FLOAT16 for t in model.graph.initializer):
        source = args.out / "float32.onnx"
        onnx.save(to_float32(model), source)
    del model
    fixed = []
    for seconds in sorted(args.seconds):
        print(f"{seconds} s", flush=True)
        fixed.append(fixed_length(source, seconds * RATE, args.outputs, args.out))
        check(source, fixed[-1], seconds * RATE, args.outputs)
    compile_all(fixed, args.out)
    (binary,) = args.out.glob("*.bin")
    binary.rename(args.out / "model.bin")
    print(args.out / "model.bin", (args.out / "model.bin").stat().st_size, "bytes")


if __name__ == "__main__":
    main()
