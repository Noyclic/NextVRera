#!/usr/bin/env python3
"""Build and validate an RTMPose-M Hand INT8 LiteRT candidate from official MMPose weights.

The model wrapper and SafeRMSNorm/GAU rewrites are adapted from the published
john-rocky/LiteRT-Models RTMPose-Hand conversion recipe (MIT; see
third_party/licenses/LiteRT-Models-MIT.txt):
https://github.com/john-rocky/LiteRT-Models/blob/5adaa31a7e733cb126f30ec25652e020ee723ece/rtmhand/scripts/build_rtmhand.py
This script adds a separate PT2E static-quantization experiment; it does not
assume that conversion success implies integer I/O or QNN compatibility.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import importlib
import importlib.machinery
import hashlib
import json
import math
import os
import random
import sys
import types
import inspect
from pathlib import Path
from typing import Any

from validate_model import audit_operator_graph

OFFICIAL_CONFIG_SHA256 = "bda61adbc430825b176a5d5a45e3ee620105cc8c3096d7e2a06a847c3d9d2366"
OFFICIAL_BASE_RUNTIME_SHA256 = "bb7df18270b1ca337192faae7a416b2dea23b45e798e832caab5781f41189d06"
OFFICIAL_CHECKPOINT_SHA256 = "b74fb5941684fe13c337b8d4fce644293e12903fed5407f8b27921f107dc6003"

IMAGE_SUFFIXES = {".jpg", ".jpeg", ".png", ".bmp", ".webp"}
MEAN = (123.675, 116.28, 103.53)
STD = (58.395, 57.12, 57.375)
EXPECTED_INPUT = [1, 3, 256, 256]
EXPECTED_OUTPUTS = [[1, 21, 512], [1, 21, 512]]


def image_paths(directory: Path) -> list[Path]:
    return sorted(p for p in directory.rglob("*")
                  if p.is_file() and p.suffix.lower() in IMAGE_SUFFIXES)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_official_source_artifacts(config_path: Path, checkpoint_path: Path) -> dict[str, str]:
    """Verify exact upstream source bytes before executing config or allowlisting checkpoint metadata."""
    config_path = config_path.resolve()
    checkpoint_path = checkpoint_path.resolve()
    base_runtime_path = (
        config_path.parent / "../../../_base_/default_runtime.py"
    ).resolve()
    expected = {
        "config": (config_path, OFFICIAL_CONFIG_SHA256),
        "base_runtime": (base_runtime_path, OFFICIAL_BASE_RUNTIME_SHA256),
        "checkpoint": (checkpoint_path, OFFICIAL_CHECKPOINT_SHA256),
    }
    verified = {}
    for label, (path, expected_sha256) in expected.items():
        if not path.is_file():
            raise ValueError(f"Official {label} file is missing: {path}")
        actual_sha256 = sha256_file(path)
        if actual_sha256 != expected_sha256:
            raise ValueError(
                f"Official {label} SHA-256 mismatch for {path}: "
                f"expected {expected_sha256}, got {actual_sha256}"
            )
        verified[label] = actual_sha256
    return verified


def audit_image_directory(directory: Path) -> list[dict]:
    """Decode and inventory every crop, rejecting corrupt, tiny, non-square or duplicate files."""
    from PIL import Image

    files = image_paths(directory)
    if not files:
        raise ValueError(f"No supported hand-crop images found in {directory}")

    entries = []
    digest_to_path: dict[str, Path] = {}
    errors = []
    for path in files:
        try:
            digest = sha256_file(path)
            with Image.open(path) as source:
                source.verify()
            with Image.open(path) as source:
                width, height = source.size
                source.load()
            if width != height:
                errors.append(f"{path}: crop must be square, got {width}x{height}")
                continue
            if min(width, height) < 64:
                errors.append(f"{path}: crop is too small ({width}x{height}); minimum is 64x64")
                continue
            previous = digest_to_path.get(digest)
            if previous is not None:
                errors.append(f"{path}: duplicate image content also exists at {previous}")
                continue
            digest_to_path[digest] = path
            entries.append({
                "path": path, "sha256": digest,
                "width": int(width), "height": int(height),
            })
        except Exception as exc:
            errors.append(f"{path}: cannot decode image ({type(exc).__name__}: {exc})")

    if errors:
        preview = "\n".join(f"  - {item}" for item in errors[:20])
        remainder = len(errors) - min(len(errors), 20)
        suffix = f"\n  - ... and {remainder} more issue(s)" if remainder else ""
        raise ValueError(
            f"Dataset audit failed for {directory}: {len(errors)} issue(s)\n"
            f"{preview}{suffix}"
        )
    return entries


def select_image_entries(entries: list[dict], limit: int, seed: int) -> list[dict]:
    """Choose a reproducible random subset rather than a filename-biased prefix."""
    if limit < 1:
        raise ValueError("Image selection limit must be positive")
    if not entries:
        raise ValueError("Cannot sample an empty image inventory")
    selected = random.Random(seed).sample(entries, k=min(limit, len(entries)))
    return sorted(selected, key=lambda item: item["path"].as_posix())


def cross_split_duplicate_hashes(calibration: list[dict], validation: list[dict]) -> list[str]:
    return sorted(
        {item["sha256"] for item in calibration}
        & {item["sha256"] for item in validation}
    )


def manifest_entries(entries: list[dict], root: Path) -> list[dict]:
    return [
        {
            "path": item["path"].relative_to(root).as_posix(),
            "sha256": item["sha256"],
            "width": item["width"],
            "height": item["height"],
        }
        for item in entries
    ]


def load_crop(path: Path):
    import numpy as np
    from PIL import Image

    # Input files must already represent square, oriented hand ROIs generated
    # by the same crop/rotation policy as the Android tracker.
    with Image.open(path) as source:
        if source.width != source.height:
            raise ValueError(
                f"Calibration image must be an already-cropped square ROI: {path} "
                f"({source.width}x{source.height})"
            )
        image = source.convert("RGB").resize((256, 256), Image.Resampling.BILINEAR)
        pixels = np.asarray(image, dtype=np.float32)
    pixels = (pixels - np.asarray(MEAN, dtype=np.float32)) / np.asarray(STD, dtype=np.float32)
    return np.transpose(pixels, (2, 0, 1))[None, ...].astype(np.float32)


def _ensure_mmdet_namespace_package(name: str, package_dir: Path) -> types.ModuleType:
    """Expose an installed MMDetection package directory without running its eager __init__."""
    current = sys.modules.get(name)
    if current is not None:
        if not hasattr(current, "__path__"):
            raise RuntimeError(
                f"Cannot selectively load {name}: an existing non-package module "
                f"occupies sys.modules[{name!r}]."
            )
        return current

    spec = importlib.machinery.ModuleSpec(name, loader=None, is_package=True)
    spec.submodule_search_locations = [str(package_dir)]
    package = types.ModuleType(name)
    package.__file__ = str(package_dir / "__init__.py")
    package.__package__ = name
    package.__path__ = [str(package_dir)]
    package.__spec__ = spec
    sys.modules[name] = package

    parent_name, _, child_name = name.rpartition(".")
    if parent_name and parent_name in sys.modules:
        setattr(sys.modules[parent_name], child_name, package)
    return package


def load_real_mmdet_cspnext():
    """Import the real CSPNeXt implementation without MMDetection's unrelated eager op imports.

    MMDetection 3.3's mmdet.models and mmdet.models.layers package initializers
    eagerly import the entire detection catalogue. That catalogue imports
    mmcv.ops (NMS, RoI and other compiled operators) even though RTMPose-M Hand
    only needs CSPNeXt's convolutional backbone. mmcv-lite intentionally omits
    mmcv._ext, so importing the catalogue fails before the required backbone is
    reached. We expose the installed package directories as namespace packages,
    then import the exact upstream Python modules used by CSPNeXt. No model
    classes or forward operations are replaced.
    """
    import mmdet
    mmdet_root = Path(mmdet.__file__).resolve().parent
    models_package = _ensure_mmdet_namespace_package(
        "mmdet.models", mmdet_root / "models"
    )
    layers_package = _ensure_mmdet_namespace_package(
        "mmdet.models.layers", mmdet_root / "models" / "layers"
    )
    _ensure_mmdet_namespace_package(
        "mmdet.models.backbones", mmdet_root / "models" / "backbones"
    )

    # Load the actual CSP layer first. The upstream CSPDarknet/CSPNeXt modules
    # import CSPLayer from the package namespace, normally populated by the
    # broad layers/__init__.py that we deliberately avoid.
    csp_layer_module = importlib.import_module(
        "mmdet.models.layers.csp_layer"
    )
    layers_package.CSPLayer = csp_layer_module.CSPLayer

    # CSPNeXt uses SPPBottleneck from the real CSPDarknet source module.
    importlib.import_module("mmdet.models.backbones.csp_darknet")
    backbone_module = importlib.import_module(
        "mmdet.models.backbones.cspnext"
    )
    backbone_class = backbone_module.CSPNeXt

    from mmdet.registry import MODELS as MMDET_MODELS
    registered_class = MMDET_MODELS.module_dict.get("CSPNeXt")
    if registered_class is not backbone_class:
        raise RuntimeError(
            "The real MMDetection CSPNeXt class did not register in "
            "mmdet.registry.MODELS."
        )
    # Preserve the familiar public package attribute without executing its
    # eager __init__.py and importing unrelated mmcv.ops extensions.
    setattr(sys.modules["mmdet.models.backbones"], "CSPNeXt", backbone_class)
    setattr(models_package, "CSPNeXt", backbone_class)
    return backbone_class


def load_real_rtmpose_head():
    """Import the upstream RTMCCHead without MMPose's unrelated eager catalogue imports.

    MMPose 1.3.2's public models initializer imports every head, including
    EDPose, which reaches compiled mmcv.ops extensions. The hand model only
    needs RTMCCHead and its narrowly scoped helpers. Expose the real package
    directories as namespace packages, then import those exact upstream
    modules; no model implementation is stubbed or replaced.
    """
    import mmpose

    root = Path(mmpose.__file__).resolve().parent
    package_paths = (
        ("mmpose.models", root / "models"),
        ("mmpose.models.heads", root / "models" / "heads"),
        ("mmpose.models.heads.coord_cls_heads",
         root / "models" / "heads" / "coord_cls_heads"),
        ("mmpose.models.losses", root / "models" / "losses"),
        ("mmpose.models.utils", root / "models" / "utils"),
        ("mmpose.codecs", root / "codecs"),
        ("mmpose.codecs.utils", root / "codecs" / "utils"),
        ("mmpose.evaluation", root / "evaluation"),
        ("mmpose.evaluation.functional", root / "evaluation" / "functional"),
        ("mmpose.utils", root / "utils"),
    )
    packages = {
        name: _ensure_mmdet_namespace_package(name, path)
        for name, path in package_paths
    }

    # RTMCCHead imports three small codec helpers and one evaluation function.
    # Load their real upstream modules and publish only those public names.
    post_processing = importlib.import_module(
        "mmpose.codecs.utils.post_processing"
    )
    codecs_utils = packages["mmpose.codecs.utils"]
    for name in (
        "get_heatmap_maximum",
        "get_simcc_maximum",
        "get_simcc_normalized",
    ):
        setattr(codecs_utils, name, getattr(post_processing, name))

    # RTMCCHead always constructs its configured loss object even when the
    # exporter never calls loss(). Register the real lightweight KL loss rather
    # than passing None (MMEngine Registry.build intentionally rejects None).
    importlib.import_module("mmpose.models.losses.classification_loss")

    importlib.import_module("mmpose.evaluation.functional.mesh_eval")
    keypoint_eval = importlib.import_module(
        "mmpose.evaluation.functional.keypoint_eval"
    )
    functional_package = packages["mmpose.evaluation.functional"]
    functional_package.simcc_pck_accuracy = keypoint_eval.simcc_pck_accuracy

    # These imports resolve only the real feature/head building blocks used by
    # RTMPose-M Hand. In particular, never import the broad heads initializer.
    head_module = importlib.import_module(
        "mmpose.models.heads.coord_cls_heads.rtmcc_head"
    )
    head_class = head_module.RTMCCHead

    from mmpose.registry import MODELS as MMPPOSE_MODELS
    if MMPPOSE_MODELS.module_dict.get("RTMCCHead") is not head_class:
        raise RuntimeError(
            "The real MMPose RTMCCHead class did not register in MMPose MODELS."
        )
    return head_class


@contextmanager
def legacy_chumpy_import_compatibility():
    """Temporarily restore Python/NumPy aliases required by legacy chumpy 0.70."""
    import numpy as np

    original_getargspec = getattr(inspect, "getargspec", None)
    added_numpy_aliases: list[str] = []
    numpy_aliases = {
        "bool": np.bool_,
        "int": np.int_,
        "float": np.float64,
        "complex": np.complex128,
        "object": np.object_,
        "unicode": np.str_,
        "str": np.str_,
    }
    try:
        if original_getargspec is None:
            inspect.getargspec = inspect.getfullargspec
        for name, value in numpy_aliases.items():
            # Check the module dictionary directly: NumPy 1.24+ deliberately
            # warns/raises for removed aliases through its module __getattr__.
            if name not in vars(np):
                setattr(np, name, value)
                added_numpy_aliases.append(name)
        yield
    finally:
        for name in added_numpy_aliases:
            try:
                delattr(np, name)
            except AttributeError:
                pass
        if original_getargspec is None and hasattr(inspect, "getargspec"):
            delattr(inspect, "getargspec")


def install_mmpose_import_stubs() -> tuple[Any, dict[str, types.ModuleType]]:
    """Install temporary optional-import stubs and return the exact modules to undo."""
    original = inspect.getsourcefile
    injected: dict[str, types.ModuleType] = {}

    def safe_getsourcefile(obj):
        try:
            return original(obj)
        except Exception:
            return None

    inspect.getsourcefile = safe_getsourcefile
    try:

        class Stub(types.ModuleType):
            __file__ = "<unused-mmpose-import-stub>"
            __spec__ = None
            __path__ = []

            def __getattr__(self, name):
                if name.startswith("__"):
                    raise AttributeError(name)
                return lambda *args, **kwargs: None

        def register(name: str, **attributes):
            # Respect installed dependencies even when they have not been imported
            # into sys.modules yet. Stubbing an installed mmdet package hides its
            # registry and makes the official CSPNeXt backbone impossible to build.
            if name in sys.modules:
                return
            parent_name = name.rpartition(".")[0]
            parent = sys.modules.get(parent_name) if parent_name else None
            try:
                if parent is not None and not hasattr(parent, "__path__"):
                    raise ModuleNotFoundError(
                        f"Parent module {parent_name} is not a package", name=name
                    )
                module = importlib.import_module(name)
            except ModuleNotFoundError as exc:
                # Missing parent packages (e.g. mmcv for mmcv.ops) are equivalent
                # to the optional submodule being unavailable. Errors raised from
                # inside an installed dependency are still surfaced, not hidden.
                if exc.name not in (name, parent_name):
                    raise
                module = Stub(name)
                for key, value in attributes.items():
                    setattr(module, key, value)
                sys.modules[name] = module
                injected[name] = module

        # If MMDetection is installed, load its real registry/backbone modules.
        # Otherwise provide narrowly scoped import-only stubs for unrelated
        # optional MMPose imports. Do not mask dependency errors inside mmdet.
        try:
            mmdet_module = importlib.import_module("mmdet")
            # A pre-existing module object is not proof that the real
            # MMDetection distribution is installed. Test doubles and other
            # integrations may reserve sys.modules["mmdet"] without package
            # metadata. Preserve that object, but do not attempt to resolve
            # upstream source paths from a module that is not a package.
            mmdet_paths = getattr(mmdet_module, "__path__", None)
            mmdet_file = getattr(mmdet_module, "__file__", None)
            has_mmdet = bool(
                mmdet_paths
                and (
                    mmdet_file is None
                    or Path(mmdet_file).is_file()
                )
            )
        except ModuleNotFoundError as exc:
            if exc.name != "mmdet":
                raise
            has_mmdet = False

        if has_mmdet:
            # Register the actual CSPNeXt implementation through its narrowly
            # required upstream modules. Do not import mmcv.ops: mmcv-lite
            # intentionally has no compiled mmcv._ext and RTMPose does not use
            # the detector-only NMS/RoI operators.
            load_real_mmdet_cspnext()
            # MMPose's RTMPose inference path uses mmpose.structures, not
            # MMDetection's detector data structures. Importing
            # mmdet.structures.bbox eagerly loads mask structures, which in
            # turn imports mmcv.ops.roi_align and requires the unavailable
            # compiled mmcv._ext binary. Do not import this unrelated
            # detection-only package; retain the real MMDetection registry,
            # backbone and utility modules needed by the hand model.
            register("mmdet.utils")
        else:
            for name in (
                "mmdet", "mmdet.models", "mmdet.models.utils", "mmdet.structures",
                "mmdet.structures.bbox",
            ):
                register(name)
            register(
                "mmdet.utils", ConfigType=dict, OptConfigType=dict, MultiConfig=dict,
                reduce_mean=lambda value: value, InstanceList=list, OptInstanceList=list,
            )
            register("mmcv.ops")

        # chumpy 0.70 also imports removed NumPy aliases (np.bool/np.int/etc.).
        # Restore those aliases only while its legacy module initializer runs.
        try:
            with legacy_chumpy_import_compatibility():
                importlib.import_module("chumpy")
        except ModuleNotFoundError as exc:
            if exc.name == "chumpy":
                register("chumpy")
            else:
                raise
        return original, injected
    except BaseException:
        # Installation can fail before the caller receives the cleanup handles.
        # Restore the process-wide hook and remove only stubs created here.
        inspect.getsourcefile = original
        for module_name, stub_module in injected.items():
            if sys.modules.get(module_name) is stub_module:
                del sys.modules[module_name]
        raise



def official_numpy_checkpoint_safe_globals(np_module) -> list:
    """Return the narrow NumPy allowlist required by the pinned official checkpoint."""
    allowed = [
        np_module.core.multiarray._reconstruct,
        np_module.core.multiarray.scalar,
        np_module.ndarray,
        np_module.dtype,
    ]
    # NumPy 2.x serializes concrete dtype instances using these dedicated
    # classes. Allow only the types actually observed in the pinned official
    # RTMPose-M Hand checkpoint; never enable unrestricted pickle loading.
    dtypes = getattr(np_module, "dtypes", None)
    for name in ("UInt8DType", "Float32DType"):
        dtype_class = getattr(dtypes, name, None)
        if dtype_class is not None and dtype_class not in allowed:
            allowed.append(dtype_class)
    return allowed


def build_torch_model(config: Path, checkpoint: str | Path):
    import torch
    import torch.nn as nn
    import torch.nn.functional as functional
    import numpy as np
    from mmengine.config import Config
    from mmengine.model import revert_sync_batchnorm
    from mmengine.runner import load_checkpoint

    original_getsourcefile, injected_stubs = install_mmpose_import_stubs()
    try:
        # Import only the actual RTMCC hand head and CSPNeXt backbone. The
        # public MMPose init_model path imports the entire detector/head
        # catalogue and fails on unrelated mmcv._ext-only operators.
        from mmdet.registry import MODELS as MMDET_MODELS

        head_class = load_real_rtmpose_head()
        # The selective import above prepared the namespace package and loaded
        # the genuine upstream head dependencies without running broad __init__.
        transformer_module = importlib.import_module(
            "mmpose.models.utils.transformer"
        )
        rtmcc_module = importlib.import_module(
            "mmpose.models.utils.rtmcc_block"
        )
        ScaleNorm = transformer_module.ScaleNorm
        RTMCCBlock = rtmcc_module.RTMCCBlock
        rope = rtmcc_module.rope
        source_config = Config.fromfile(str(config))
        model_config = source_config.model
        if model_config.get("neck") is not None:
            raise RuntimeError(
                "This exporter expects the pinned RTMPose-M Hand model without a neck."
            )

        def safe_rms_norm(self, value):
            scaled = value * (1.0 / 64.0)
            norm = torch.sqrt(
                (scaled * scaled).sum(dim=-1, keepdim=True) + 1e-12
            ) * (64.0 * self.scale)
            return value / norm.clamp(min=self.eps) * self.g

        def gau_broadcast_reduce(self, inputs):
            value = self.ln(inputs)
            uv = self.act_fn(self.uv(value))
            u, v, base = torch.split(uv, [self.e, self.e, self.s], dim=2)
            base = base.unsqueeze(2) * self.gamma[None, None, :] + self.beta
            if self.pos_enc:
                base = rope(base, dim=1)
            query, key = torch.unbind(base, dim=2)
            query_key = (query.unsqueeze(2) * key.unsqueeze(1)).sum(-1)
            if self.use_rel_bias:
                bias = self.rel_pos_bias(query.size(1))
                query_key = query_key + bias[:, :query.size(1), :key.size(1)]
            kernel = torch.square(functional.relu(query_key / self.sqrt_s))
            value = u * (kernel.unsqueeze(-1) * v.unsqueeze(1)).sum(2)
            return self.o(value)

        ScaleNorm.forward = safe_rms_norm
        RTMCCBlock._forward = gau_broadcast_reduce

        backbone_config = dict(model_config.backbone)
        backbone_config.pop("_scope_", None)
        # The pose checkpoint supplies the complete backbone weights. Do not
        # download a second ImageNet/pretraining checkpoint through init_cfg.
        backbone_config["init_cfg"] = None
        backbone = MMDET_MODELS.build(backbone_config)
        backbone = revert_sync_batchnorm(backbone)

        head_config = dict(model_config.head)
        head_config.pop("type", None)
        # Preserve the official KLDiscretLoss configuration/registration;
        # RTMCCHead requires its loss object at construction, but forward never
        # invokes it. Only the decoder is outside this raw SimCC export graph.
        head_config["decoder"] = None
        head = head_class(**head_config)

        class RTMPoseMHandWrapper(nn.Module):
            def __init__(self, backbone_module, head_module):
                super().__init__()
                self.backbone = backbone_module
                self.head = head_module

            def forward(self, image):
                features = self.backbone(image)
                outputs = self.head(
                    features if isinstance(features, (list, tuple)) else (features,)
                )
                if not isinstance(outputs, (list, tuple)) or len(outputs) != 2:
                    raise RuntimeError(
                        "RTMPose-M Hand head must return ordered SimCC X/Y outputs."
                    )
                return outputs[0], outputs[1]

        model = RTMPoseMHandWrapper(backbone, head).eval()

        # Keep PyTorch's safe weights-only loader enabled and allow only the
        # NumPy reconstruction primitives required by this trusted checkpoint.
        safe_checkpoint_globals = official_numpy_checkpoint_safe_globals(np)

        with torch.serialization.safe_globals(safe_checkpoint_globals):
            checkpoint_data = load_checkpoint(
                model, str(checkpoint), map_location="cpu"
            )

        checkpoint_state = checkpoint_data.get("state_dict", {})
        if not isinstance(checkpoint_state, dict):
            raise RuntimeError("Official checkpoint does not contain a state_dict mapping.")
        normalized_state = {
            (key[7:] if key.startswith("module.") else key): value
            for key, value in checkpoint_state.items()
        }
        model_keys = model.state_dict()
        required_keys = {
            key for key in model_keys
            if key.startswith(("backbone.", "head."))
        }
        missing_keys = sorted(required_keys - set(normalized_state))
        if missing_keys:
            raise RuntimeError(
                "Official checkpoint is missing RTMPose backbone/head weights: "
                + ", ".join(missing_keys[:12])
            )
        mismatched_shapes = []
        for key in required_keys:
            value = normalized_state.get(key)
            if value is not None and tuple(value.shape) != tuple(model_keys[key].shape):
                mismatched_shapes.append(
                    f"{key}: checkpoint {tuple(value.shape)} != model {tuple(model_keys[key].shape)}"
                )
        if mismatched_shapes:
            raise RuntimeError(
                "Official checkpoint has incompatible RTMPose parameter shapes: "
                + "; ".join(mismatched_shapes[:8])
            )
        model.to("cpu")
        return model.eval()
    finally:
        # Do not leak process-wide import hooks or temporary optional modules.
        inspect.getsourcefile = original_getsourcefile
        for module_name, stub_module in injected_stubs.items():
            if sys.modules.get(module_name) is stub_module:
                del sys.modules[module_name]



def module_training_summary(module) -> dict:
    """Return bounded training-mode metadata without toggling module state."""
    named_modules = getattr(module, "named_modules", None)
    if callable(named_modules):
        try:
            records = list(named_modules())
        except Exception as exc:
            raise RuntimeError(
                f"Could not inspect module modes: {type(exc).__name__}: {exc}"
            ) from exc
    else:
        modules = getattr(module, "modules", None)
        if not callable(modules):
            records = [("", module)]
        else:
            try:
                records = [
                    ("" if index == 0 else str(index), child)
                    for index, child in enumerate(modules())
                ]
            except Exception as exc:
                raise RuntimeError(
                    f"Could not enumerate module modes: {type(exc).__name__}: {exc}"
                ) from exc
    training = [
        name or "<root>"
        for name, child in records
        if hasattr(child, "training") and bool(child.training)
    ]
    return {
        "module_count": len(records),
        "training_module_count": len(training),
        "training_module_names": training[:20],
    }


def assert_source_model_eval(module, stage: str) -> dict:
    """Require the original eager model to be genuinely in eval mode."""
    summary = module_training_summary(module)
    if summary["training_module_count"]:
        raise RuntimeError(
            f"{stage} must start from eval mode; training modules: "
            + ", ".join(summary["training_module_names"])
        )
    return summary


def mark_export_graph_eval(module, stage: str) -> dict:
    """Mark a frozen export/PT2E GraphModule as eval without calling unsupported eval()."""
    modules = getattr(module, "modules", None)
    if not callable(modules):
        raise RuntimeError(f"{stage} did not return a torch module with modules().")
    try:
        children = list(modules())
    except Exception as exc:
        raise RuntimeError(
            f"Could not enumerate {stage} modules: {type(exc).__name__}: {exc}"
        ) from exc
    if not children:
        children = [module]

    # torch.export.export(...).module() returns an ExportedProgram GraphModule
    # whose eval() raises NotImplementedError and whose training flag defaults
    # to True even when the source model was already in eval mode. The captured
    # graph has already frozen eval-time behavior; update only the Python mode
    # metadata instead of attempting to re-trace or mutate its computation.
    for child in children:
        if hasattr(child, "training"):
            try:
                child.training = False
            except Exception as exc:
                raise RuntimeError(
                    f"Could not mark a {stage} submodule as eval: "
                    f"{type(exc).__name__}: {exc}"
                ) from exc

    summary = module_training_summary(module)
    if summary["training_module_count"]:
        raise RuntimeError(
            f"{stage} still contains training-mode modules: "
            + ", ".join(summary["training_module_names"])
        )
    return summary


def capture_model_for_pt2e(model, sample_args, torch):
    """Use the capture API documented for the installed PyTorch generation."""
    version_text = str(torch.__version__).split("+", 1)[0]
    try:
        version = tuple(int(part) for part in version_text.split(".")[:2])
    except ValueError as exc:
        raise RuntimeError(f"Cannot parse PyTorch version: {torch.__version__}") from exc

    if version >= (2, 6):
        exported = torch.export.export(model, sample_args).module()
        mark_export_graph_eval(exported, "torch.export capture")
        return exported, "torch.export.export"
    try:
        from torch._export import capture_pre_autograd_graph
    except ImportError as exc:
        raise RuntimeError(
            f"PyTorch {torch.__version__} needs torch._export.capture_pre_autograd_graph "
            "for the documented PT2E capture path."
        ) from exc
    exported = capture_pre_autograd_graph(model, sample_args)
    mark_export_graph_eval(exported, "pre-autograd PT2E capture")
    return exported, "torch._export.capture_pre_autograd_graph"


def interpreter_class():
    try:
        from ai_edge_litert.interpreter import Interpreter
        return Interpreter
    except ImportError:
        try:
            from tensorflow.lite import Interpreter
            return Interpreter
        except ImportError as exc:
            raise RuntimeError("Install ai-edge-litert to inspect the exported TFLite file.") from exc



def collect_div_operator_diagnostics(interpreter, include_runtime_values: bool = False) -> dict:
    """Describe every quantized DIV node, including whether its denominator encodes zero."""
    import numpy as np

    get_ops = getattr(interpreter, "_get_ops_details", None)
    if not callable(get_ops):
        return {
            "status": "UNAVAILABLE",
            "div_count": 0,
            "operators": [],
            "error": "LiteRT interpreter does not expose operator details.",
        }
    try:
        raw_ops = list(get_ops())
        tensor_details = {
            int(item.get("index", -1)): item
            for item in interpreter.get_tensor_details()
        }
    except Exception as exc:
        return {
            "status": "UNAVAILABLE",
            "div_count": 0,
            "operators": [],
            "error": f"{type(exc).__name__}: {exc}",
        }

    def describe_tensor(tensor_index: int, role: str) -> dict:
        detail = tensor_details.get(tensor_index)
        if detail is None:
            return {"index": tensor_index, "role": role, "error": "Tensor metadata unavailable."}
        qp = detail.get("quantization_parameters") or {}
        scales = [float(value) for value in qp.get("scales", [])]
        zero_points = [int(value) for value in qp.get("zero_points", [])]
        record = {
            "index": tensor_index,
            "role": role,
            "name": str(detail.get("name", "")),
            "shape": [int(value) for value in detail.get("shape", [])],
            "dtype": str(np.dtype(detail.get("dtype"))),
            "scales": scales,
            "zero_points": zero_points,
            "quantized_dimension": int(qp.get("quantized_dimension", 0)),
        }
        if include_runtime_values:
            try:
                values = np.asarray(interpreter.get_tensor(tensor_index))
                record["runtime_values"] = {
                    "shape": [int(value) for value in values.shape],
                    "size": int(values.size),
                    "dtype": str(values.dtype),
                }
                if values.size and np.issubdtype(values.dtype, np.number):
                    finite_values = values[np.isfinite(values)] if np.issubdtype(
                        values.dtype, np.floating
                    ) else values.reshape(-1)
                    if finite_values.size:
                        record["runtime_values"]["min"] = float(np.min(finite_values))
                        record["runtime_values"]["max"] = float(np.max(finite_values))
                    if values.size <= 16:
                        record["runtime_values"]["sample"] = values.reshape(-1).tolist()
                    if len(zero_points) == 1 and np.issubdtype(values.dtype, np.integer):
                        record["runtime_values"]["quantized_zero_fraction"] = float(
                            np.mean(values == zero_points[0])
                        )
                        record["runtime_values"]["all_quantized_zero"] = bool(
                            np.all(values == zero_points[0])
                        )
            except Exception as exc:
                record["runtime_values_error"] = f"{type(exc).__name__}: {exc}"
        return record

    operators = []
    for ordinal, op in enumerate(raw_ops):
        name = str(op.get("op_name", "UNKNOWN")).upper()
        if name not in {"DIV", "DIVIDE"}:
            continue
        inputs = [
            int(value) for value in op.get("inputs", [])
            if int(value) >= 0
        ]
        outputs = [
            int(value) for value in op.get("outputs", [])
            if int(value) >= 0
        ]
        input_records = [
            describe_tensor(
                tensor_index,
                "numerator" if slot == 0 else "denominator" if slot == 1 else f"input_{slot}",
            )
            for slot, tensor_index in enumerate(inputs)
        ]
        operators.append({
            "node_index": int(op.get("index", ordinal)),
            "operator": name,
            "inputs": input_records,
            "outputs": [describe_tensor(tensor_index, "output") for tensor_index in outputs],
        })
    return {
        "status": "AVAILABLE",
        "div_count": len(operators),
        "operators": operators[:64],
        "truncated": len(operators) > 64,
        "runtime_values_requested": bool(include_runtime_values),
    }


# Diagnostic runs of non-default PTQ recipes (for example 16-bit activations) set this
# flag so parity can be measured. It is False for every runtime-eligible path.
DIAGNOSTIC_ALLOW_INT16 = False


def _affine_integer_dtypes():
    import numpy as np
    return (np.int8, np.uint8) + ((np.int16,) if DIAGNOSTIC_ALLOW_INT16 else ())


def quantize_input(value, detail):
    import numpy as np
    dtype = np.dtype(detail["dtype"])
    supported_integer_dtypes = _affine_integer_dtypes()
    if np.issubdtype(dtype, np.integer) and dtype.type not in supported_integer_dtypes:
        raise RuntimeError(
            f"RTMPose input integer dtype {dtype.name} is not supported; "
            "only affine INT8/UINT8 are allowed, with INT16 reserved for diagnostic runs."
        )
    if dtype.type not in supported_integer_dtypes:
        return np.asarray(value).astype(dtype)
    qp = detail.get("quantization_parameters") or {}
    scales = np.asarray(qp.get("scales", []), dtype=np.float32)
    zero_points = np.asarray(qp.get("zero_points", []), dtype=np.float32)
    if scales.size != 1 or zero_points.size != 1 or not math.isfinite(float(scales[0])) or scales[0] <= 0:
        raise RuntimeError("RTMPose input requires valid per-tensor affine quantization.")
    info = np.iinfo(dtype)
    return np.clip(np.rint(value / scales[0] + zero_points[0]), info.min, info.max).astype(dtype)


def dequantize_output(value, detail):
    """Convert LiteRT output to float32, validating the complete affine metadata contract."""
    import numpy as np

    value = np.asarray(value)
    dtype = np.dtype(detail["dtype"])
    if dtype in (np.float16, np.float32):
        return value.astype(np.float32)
    if dtype not in _affine_integer_dtypes() or not np.issubdtype(value.dtype, np.integer):
        raise RuntimeError(
            f"RTMPose output dtype {dtype.name} is neither float nor supported quantized INT8/UINT8."
        )

    qp = detail.get("quantization_parameters") or {}
    scales = np.asarray(qp.get("scales", []), dtype=np.float32).reshape(-1)
    raw_zero_points = np.asarray(qp.get("zero_points", [])).reshape(-1)
    if (
        scales.size == 0
        or scales.size != raw_zero_points.size
        or not np.all(np.isfinite(scales))
        or np.any(scales <= 0)
        or not np.issubdtype(raw_zero_points.dtype, np.integer)
    ):
        raise RuntimeError("RTMPose output has invalid affine quantization.")
    limits = np.iinfo(dtype)
    if np.any(raw_zero_points < limits.min) or np.any(raw_zero_points > limits.max):
        raise RuntimeError("RTMPose output zero-points are outside the tensor dtype range.")

    zero_points = raw_zero_points.astype(np.float32)
    if scales.size == 1:
        return (value.astype(np.float32) - zero_points[0]) * scales[0]

    axis = int(qp.get("quantized_dimension", -1))
    if axis < 0 or axis >= value.ndim or value.shape[axis] != scales.size:
        raise RuntimeError(
            "RTMPose output per-axis quantization metadata does not match the tensor shape."
        )
    broadcast = [1] * value.ndim
    broadcast[axis] = scales.size
    return (
        value.astype(np.float32) - zero_points.reshape(broadcast)
    ) * scales.reshape(broadcast)


def run_litert(interpreter, image):
    details = interpreter.get_input_details()
    if len(details) != 1:
        raise RuntimeError(f"Expected one LiteRT input, found {len(details)}")
    input_detail = details[0]
    interpreter.set_tensor(input_detail["index"], quantize_input(image, input_detail))
    try:
        interpreter.invoke()
    except Exception as exc:
        diagnostics = collect_div_operator_diagnostics(
            interpreter, include_runtime_values=True
        )
        raise RuntimeError(
            "LiteRT invoke failed after input was set; quantized DIV nodes: "
            + json.dumps(diagnostics, sort_keys=True)
        ) from exc
    outputs = interpreter.get_output_details()
    if len(outputs) != 2:
        raise RuntimeError(f"Expected two SimCC outputs, found {len(outputs)}")
    return tuple(
        dequantize_output(interpreter.get_tensor(item["index"]), item)[0]
        for item in outputs
    )


def run_torch(model, image):
    import torch
    tensor = torch.from_numpy(image)
    with torch.inference_mode():
        x, y = model(tensor)
    return x.detach().cpu().numpy()[0], y.detach().cpu().numpy()[0]


def decoded_coordinates(simcc_x, simcc_y):
    import numpy as np
    x = np.argmax(simcc_x, axis=-1).astype(np.float32) / 2.0
    y = np.argmax(simcc_y, axis=-1).astype(np.float32) / 2.0
    return np.stack((x, y), axis=-1)


def compare_predictions(reference, candidate):
    import numpy as np
    ref_x, ref_y = reference
    got_x, got_y = candidate
    if ref_x.shape != (21, 512) or ref_y.shape != (21, 512):
        raise RuntimeError(f"Reference SimCC shapes are invalid: {ref_x.shape}, {ref_y.shape}")
    if got_x.shape != ref_x.shape or got_y.shape != ref_y.shape:
        raise RuntimeError(f"Candidate SimCC shapes differ: {got_x.shape}, {got_y.shape}")
    ref_points = decoded_coordinates(ref_x, ref_y)
    got_points = decoded_coordinates(got_x, got_y)
    errors = np.linalg.norm(ref_points - got_points, axis=-1)
    return {
        "joint_count": int(errors.size),
        "_joint_errors_px": errors.tolist(),
        "mean_error_px": float(np.mean(errors)),
        "median_error_px": float(np.median(errors)),
        "p95_error_px": float(np.percentile(errors, 95)),
        "max_error_px": float(np.max(errors)),
        "joints_within_2px_percent": float(np.mean(errors <= 2.0) * 100.0),
        "joints_within_4px_percent": float(np.mean(errors <= 4.0) * 100.0),
        "simcc_x_argmax_agreement_percent": float(
            np.mean(np.argmax(ref_x, axis=-1) == np.argmax(got_x, axis=-1)) * 100.0
        ),
        "simcc_y_argmax_agreement_percent": float(
            np.mean(np.argmax(ref_y, axis=-1) == np.argmax(got_y, axis=-1)) * 100.0
        ),
    }


def tensor_record(detail: dict) -> dict:
    import numpy as np
    qp = detail.get("quantization_parameters") or {}
    scales = [float(x) for x in qp.get("scales", [])]
    zero_points = [int(x) for x in qp.get("zero_points", [])]
    dtype = np.dtype(detail["dtype"])
    valid_range = (
        (-128, 127) if dtype == np.int8 else
        (0, 255) if dtype == np.uint8 else
        (-32768, 32767) if dtype == np.int16 and DIAGNOSTIC_ALLOW_INT16 else
        None
    )
    valid = (
        valid_range is not None and bool(scales) and len(scales) == len(zero_points)
        and all(math.isfinite(x) and x > 0 for x in scales)
        and all(valid_range[0] <= x <= valid_range[1] for x in zero_points)
    )
    shape = [int(x) for x in detail.get("shape", [])]
    axis = int(qp.get("quantized_dimension", 0))
    if valid and len(scales) > 1:
        valid = 0 <= axis < len(shape) and shape[axis] == len(scales)
    return {
        "name": str(detail.get("name", "")),
        "shape": shape,
        "dtype": dtype.name,
        "scales": scales,
        "zero_points": zero_points,
        "quantized_dimension": axis,
        "has_valid_affine_quantization": valid,
    }


def parity_thresholds_valid(max_mean_error_px: float, max_p95_error_px: float,
                            min_within_4px_percent: float,
                            max_image_mean_error_px: float,
                            max_image_p95_error_px: float,
                            max_joint_error_px: float) -> bool:
    """Reject NaN/inf as well as nonsensical global and per-image thresholds."""
    values = (
        max_mean_error_px, max_p95_error_px, min_within_4px_percent,
        max_image_mean_error_px, max_image_p95_error_px, max_joint_error_px,
    )
    return (
        all(math.isfinite(value) for value in values)
        and max_mean_error_px > 0.0
        and max_p95_error_px > 0.0
        and max_image_mean_error_px > 0.0
        and max_image_p95_error_px > 0.0
        and max_joint_error_px > 0.0
        and 0.0 <= min_within_4px_percent <= 100.0
    )


def parity_gate_errors(metrics: dict | None, label: str, *, max_mean_error_px: float,
                       max_p95_error_px: float, min_within_4px_percent: float,
                       max_image_mean_error_px: float,
                       max_image_p95_error_px: float,
                       max_joint_error_px: float) -> list[str]:
    """Require bounded decoded-keypoint parity; this is not a ground-truth accuracy score."""
    if metrics is None:
        return [f"{label}: parity metrics are missing"]
    required = (
        "joint_count", "image_count", "mean_error_px", "p95_error_px",
        "joints_within_4px_percent", "max_image_mean_error_px",
        "max_image_p95_error_px", "max_error_px",
    )
    missing = [key for key in required if key not in metrics]
    if missing:
        return [f"{label}: missing parity metric(s): {', '.join(missing)}"]
    try:
        joint_count = float(metrics["joint_count"])
        image_count = float(metrics["image_count"])
    except (TypeError, ValueError, OverflowError):
        return [f"{label}: joint/image counts are not valid numbers"]
    if (
        not math.isfinite(joint_count) or not math.isfinite(image_count)
        or not joint_count.is_integer() or not image_count.is_integer()
        or joint_count < 21 or image_count < 1
    ):
        return [f"{label}: parity set contains fewer than 21 decoded joints or no valid images"]
    if joint_count != image_count * 21:
        return [
            f"{label}: inconsistent sample counts ({int(joint_count)} joints for "
            f"{int(image_count)} images; expected exactly 21 joints per image)"
        ]
    try:
        values = {key: float(metrics[key]) for key in required[2:]}
    except (TypeError, ValueError, OverflowError):
        return [f"{label}: parity metrics contain non-numeric values"]
    if not all(math.isfinite(value) for value in values.values()):
        return [f"{label}: parity metrics contain NaN or infinity"]
    errors = []
    for key in ("mean_error_px", "p95_error_px",
                "max_image_mean_error_px", "max_image_p95_error_px", "max_error_px"):
        if values[key] < 0.0:
            errors.append(f"{label}: {key} cannot be negative")
    percentage = values["joints_within_4px_percent"]
    if not 0.0 <= percentage <= 100.0:
        errors.append(
            f"{label}: joints_within_4px_percent must be between 0 and 100"
        )
    if values["mean_error_px"] > max_mean_error_px:
        errors.append(
            f"{label}: mean decoded-joint drift {values['mean_error_px']:.3f}px exceeds "
            f"{max_mean_error_px:.3f}px"
        )
    if values["p95_error_px"] > max_p95_error_px:
        errors.append(
            f"{label}: P95 decoded-joint drift {values['p95_error_px']:.3f}px exceeds "
            f"{max_p95_error_px:.3f}px"
        )
    if values["joints_within_4px_percent"] < min_within_4px_percent:
        errors.append(
            f"{label}: only {values['joints_within_4px_percent']:.2f}% of joints are within "
            f"4px; minimum is {min_within_4px_percent:.2f}%"
        )
    if values["max_image_mean_error_px"] > max_image_mean_error_px:
        errors.append(
            f"{label}: worst per-image mean drift {values['max_image_mean_error_px']:.3f}px "
            f"exceeds {max_image_mean_error_px:.3f}px"
        )
    if values["max_image_p95_error_px"] > max_image_p95_error_px:
        errors.append(
            f"{label}: worst per-image P95 drift {values['max_image_p95_error_px']:.3f}px "
            f"exceeds {max_image_p95_error_px:.3f}px"
        )
    if values["max_error_px"] > max_joint_error_px:
        errors.append(
            f"{label}: worst single-joint drift {values['max_error_px']:.3f}px "
            f"exceeds {max_joint_error_px:.3f}px"
        )
    return errors




def aggregate_parity_rows(rows: list[dict]) -> dict | None:
    """Aggregate decoded joint drift across a set of crops."""
    if not rows:
        return None
    import numpy as np
    joint_errors = np.asarray(
        [value for row in rows for value in row["_joint_errors_px"]],
        dtype=np.float32,
    )
    image_means = [float(row["mean_error_px"]) for row in rows]
    image_p95s = [float(row["p95_error_px"]) for row in rows]
    return {
        "joint_count": int(joint_errors.size),
        "image_count": len(rows),
        "max_image_mean_error_px": max(image_means),
        "max_image_p95_error_px": max(image_p95s),
        "mean_error_px": float(np.mean(joint_errors)),
        "median_error_px": float(np.median(joint_errors)),
        "p95_error_px": float(np.percentile(joint_errors, 95)),
        "max_error_px": float(np.max(joint_errors)),
        "joints_within_2px_percent": float(np.mean(joint_errors <= 2.0) * 100.0),
        "joints_within_4px_percent": float(np.mean(joint_errors <= 4.0) * 100.0),
        "simcc_x_argmax_agreement_percent": float(
            np.mean([row["simcc_x_argmax_agreement_percent"] for row in rows])
        ),
        "simcc_y_argmax_agreement_percent": float(
            np.mean([row["simcc_y_argmax_agreement_percent"] for row in rows])
        ),
    }


def export_fp32_litert_baseline(
    model,
    sample_args,
    validation_paths: list[Path],
    output: Path,
    report_path: Path,
    probe_limit: int,
    litert_torch_module,
    thresholds: dict,
    smoke_test: bool,
) -> dict:
    """Export a float LiteRT graph and gate it against the eager official checkpoint."""
    import numpy as np

    output.parent.mkdir(parents=True, exist_ok=True)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report = {
        "status": "FP32_BASELINE_FAILED",
        "runtime_eligible": False,
        "smoke_test": bool(smoke_test),
        "model": str(output.resolve()),
        "errors": [],
    }
    try:
        edge_model = litert_torch_module.convert(model, sample_args)
        edge_model.export(str(output))
        if not output.is_file() or output.stat().st_size <= 0:
            raise RuntimeError("LiteRT Torch converter did not create the FP32 baseline.")
        interpreter = interpreter_class()(model_path=str(output))
        interpreter.allocate_tensors()
        input_details = interpreter.get_input_details()
        output_details = interpreter.get_output_details()
        report["inputs"] = [
            {"name": str(item["name"]), "shape": [int(v) for v in item["shape"]],
             "dtype": np.dtype(item["dtype"]).name}
            for item in input_details
        ]
        report["outputs"] = [
            {"name": str(item["name"]), "shape": [int(v) for v in item["shape"]],
             "dtype": np.dtype(item["dtype"]).name}
            for item in output_details
        ]
        if len(input_details) != 1:
            report["errors"].append(
                f"Expected one FP32 input, found {len(input_details)}."
            )
        elif (
            report["inputs"][0]["shape"] != EXPECTED_INPUT
            or report["inputs"][0]["dtype"] != "float32"
        ):
            report["errors"].append(
                f"FP32 input contract mismatch: {report['inputs']}"
            )
        if len(output_details) != 2:
            report["errors"].append(
                f"Expected two FP32 SimCC outputs, found {len(output_details)}."
            )
        elif (
            [item["shape"] for item in report["outputs"]] != EXPECTED_OUTPUTS
            or any(item["dtype"] != "float32" for item in report["outputs"])
        ):
            report["errors"].append(
                f"FP32 SimCC output contract mismatch: {report['outputs']}"
            )

        probe_rows = []
        if not report["errors"]:
            for image_path in validation_paths[:probe_limit]:
                image = load_crop(image_path)
                torch_reference = run_torch(model, image)
                litert_prediction = run_litert(interpreter, image)
                probe_rows.append(compare_predictions(torch_reference, litert_prediction))
        report["probe_count"] = len(probe_rows)
        report["parity_vs_pytorch"] = aggregate_parity_rows(probe_rows)
        report["parity_thresholds"] = thresholds
        if not report["errors"]:
            report["errors"].extend(parity_gate_errors(
                report["parity_vs_pytorch"],
                "FP32 LiteRT baseline vs PyTorch",
                max_mean_error_px=thresholds["max_mean_error_px"],
                max_p95_error_px=thresholds["max_p95_error_px"],
                min_within_4px_percent=thresholds["min_within_4px_percent"],
                max_image_mean_error_px=thresholds["max_image_mean_error_px"],
                max_image_p95_error_px=thresholds["max_image_p95_error_px"],
                max_joint_error_px=thresholds["max_joint_error_px"],
            ))
        report["status"] = (
            "FP32_BASELINE_PASS" if not report["errors"] else "FP32_BASELINE_REJECTED"
        )
        report["model_size_bytes"] = output.stat().st_size
        report["model_sha256"] = sha256_file(output)
        report["limitations"] = [
            "This is an unquantized reference graph, not an INT8 model.",
            "A smoke-only baseline uses synthetic crops and is not eligible for runtime integration.",
            "The separate LiteRT Quantizer path must pass integer graph and held-out parity gates.",
        ]
    except Exception as exc:
        report["errors"].append(f"{type(exc).__name__}: {exc}")
        if output.is_file():
            report["model_size_bytes"] = output.stat().st_size
            report["model_sha256"] = sha256_file(output)
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True, help="Official MMPose RTMPose-M Hand config (Hand5-trained).")
    parser.add_argument("--checkpoint", type=Path, required=True, help="Local official MMPose .pth file; SHA-256 is pinned and verified before loading.")
    parser.add_argument("--calibration-dir", type=Path, required=True,
                        help="Directory of representative, already-cropped hand ROIs.")
    parser.add_argument("--validation-dir", type=Path, required=True,
                        help="Separate held-out hand ROI directory; never use calibration images here.")
    parser.add_argument("--output", type=Path, required=True, help="Output INT8 candidate .tflite.")
    parser.add_argument("--fp32-output", type=Path,
                        help="Optional clean FP32 LiteRT baseline for the separate LiteRT Quantizer path.")
    parser.add_argument("--fp32-report", type=Path,
                        help="Optional JSON report path for the FP32 baseline.")
    parser.add_argument("--fp32-probe-limit", type=int, default=4,
                        help="Maximum held-out crops used to compare FP32 LiteRT against PyTorch.")
    parser.add_argument("--fp32-only", action="store_true",
                        help="Export and validate only the FP32 baseline; skip the PT2E experiment.")
    parser.add_argument("--fp16-reference", type=Path,
                        help="Optional existing RTMPose-Hand FP16 .tflite for parity comparison.")
    parser.add_argument("--calibration-limit", type=int, default=512)
    parser.add_argument("--validation-limit", type=int, default=128)
    parser.add_argument("--seed", type=int, default=20261202,
                        help="Seed for reproducible random calibration/validation sampling.")
    parser.add_argument("--max-mean-error-px", type=float, default=2.0,
                        help="Maximum mean decoded-joint drift against PyTorch reference.")
    parser.add_argument("--max-p95-error-px", type=float, default=4.0,
                        help="Maximum P95 decoded-joint drift against PyTorch reference.")
    parser.add_argument("--max-joint-error-px", type=float, default=12.0,
                        help="Maximum allowed drift for any single decoded joint.")
    parser.add_argument("--min-within-4px-percent", type=float, default=95.0,
                        help="Minimum percentage of decoded joints within 4 px of reference.")
    parser.add_argument("--max-image-mean-error-px", type=float, default=4.0,
                        help="Maximum mean decoded-joint drift on any single validation crop.")
    parser.add_argument("--max-image-p95-error-px", type=float, default=8.0,
                        help="Maximum P95 decoded-joint drift on any single validation crop.")
    parser.add_argument("--report", type=Path)
    parser.add_argument(
        "--smoke-test", action="store_true",
        help="Run an export-pipeline smoke test; bypasses parity rejection and NEVER creates a runtime-eligible model.",
    )
    args = parser.parse_args()

    if not args.config.is_file():
        parser.error(f"MMPose config not found: {args.config}")
    try:
        source_hashes = verify_official_source_artifacts(args.config, args.checkpoint)
    except ValueError as exc:
        parser.error(str(exc))
    if not args.calibration_dir.is_dir() or not args.validation_dir.is_dir():
        parser.error("Both calibration and validation directories must exist.")
    if args.calibration_limit < 1 or args.validation_limit < 1 or args.fp32_probe_limit < 1:
        parser.error("Image limits and FP32 probe limit must be positive.")
    if args.fp32_only and not args.fp32_output:
        parser.error("--fp32-only requires --fp32-output.")
    try:
        calibration_inventory = audit_image_directory(args.calibration_dir)
        validation_inventory = audit_image_directory(args.validation_dir)
    except ValueError as exc:
        parser.error(str(exc))
    overlap = cross_split_duplicate_hashes(calibration_inventory, validation_inventory)
    if overlap:
        parser.error(
            f"Calibration/validation leakage: {len(overlap)} identical image(s) "
            "found across the complete directories."
        )
    calibration_entries = select_image_entries(
        calibration_inventory, args.calibration_limit, args.seed
    )
    validation_entries = select_image_entries(
        validation_inventory, args.validation_limit, args.seed + 1
    )
    calibration = [item["path"] for item in calibration_entries]
    validation = [item["path"] for item in validation_entries]
    if not parity_thresholds_valid(
        args.max_mean_error_px, args.max_p95_error_px, args.min_within_4px_percent,
        args.max_image_mean_error_px, args.max_image_p95_error_px,
        args.max_joint_error_px
    ):
        parser.error(
            "Parity thresholds must be finite and positive; percentage must be in [0, 100]."
        )

    calibration_hashes = {item["sha256"] for item in calibration_entries}
    validation_hashes = {item["sha256"] for item in validation_entries}

    import numpy as np
    import torch
    torch.set_num_threads(max(1, min(4, os.cpu_count() or 1)))
    model = build_torch_model(args.config, args.checkpoint)
    module_modes = {
        "source_model": assert_source_model_eval(model, "RTMPose-M Hand source model")
    }
    sample = load_crop(calibration[0])
    sample_args = (torch.from_numpy(sample),)

    import litert_torch
    fp32_report = None
    if args.fp32_output:
        fp32_report_path = args.fp32_report or args.fp32_output.with_suffix(".report.json")
        fp32_report = export_fp32_litert_baseline(
            model=model,
            sample_args=sample_args,
            validation_paths=validation,
            output=args.fp32_output,
            report_path=fp32_report_path,
            probe_limit=min(args.fp32_probe_limit, len(validation)),
            litert_torch_module=litert_torch,
            thresholds={
                "max_mean_error_px": args.max_mean_error_px,
                "max_p95_error_px": args.max_p95_error_px,
                "min_within_4px_percent": args.min_within_4px_percent,
                "max_image_mean_error_px": args.max_image_mean_error_px,
                "max_image_p95_error_px": args.max_image_p95_error_px,
                "max_joint_error_px": args.max_joint_error_px,
            },
            smoke_test=args.smoke_test,
        )
        if fp32_report["status"] != "FP32_BASELINE_PASS":
            return 2
        if args.fp32_only:
            return 0

    # PT2E static quantization: representative crops populate activation observers.
    from torchao.quantization.pt2e.quantize_pt2e import prepare_pt2e, convert_pt2e
    from litert_torch.quantize.pt2e_quantizer import (
        get_symmetric_quantization_config, PT2EQuantizer,
    )
    from litert_torch.quantize.quant_config import QuantConfig
    import litert_torch

    pt2e_quantizer = PT2EQuantizer().set_global(
        get_symmetric_quantization_config(is_per_channel=True, is_dynamic=False)
    )
    exported, pt2e_capture_api = capture_model_for_pt2e(model, sample_args, torch)
    module_modes["captured_graph"] = module_training_summary(exported)
    prepared = prepare_pt2e(exported, pt2e_quantizer)
    module_modes["prepared_pt2e"] = mark_export_graph_eval(
        prepared, "prepared PT2E graph"
    )
    for image_path in calibration:
        prepared(torch.from_numpy(load_crop(image_path)))
    quantized_model = convert_pt2e(prepared, fold_quantize=False)
    module_modes["converted_pt2e"] = mark_export_graph_eval(
        quantized_model, "converted PT2E graph"
    )
    edge_model = litert_torch.convert(
        quantized_model, sample_args,
        quant_config=QuantConfig(pt2e_quantizer=pt2e_quantizer),
    )

    args.output.parent.mkdir(parents=True, exist_ok=True)
    edge_model.export(str(args.output))

    interpreter = interpreter_class()(model_path=str(args.output))
    interpreter.allocate_tensors()
    input_records = [tensor_record(item) for item in interpreter.get_input_details()]
    output_records = [tensor_record(item) for item in interpreter.get_output_details()]
    errors: list[str] = []
    if len(input_records) != 1 or input_records[0]["shape"] != EXPECTED_INPUT:
        errors.append(f"input contract mismatch: {input_records}")
    if len(output_records) != 2 or [x["shape"] for x in output_records] != EXPECTED_OUTPUTS:
        errors.append(f"SimCC output contract mismatch: {output_records}")
    graph_audit = audit_operator_graph(interpreter)
    errors.extend(graph_audit["errors"])

    for label, records in (("input", input_records), ("output", output_records)):
        for record in records:
            if record["dtype"] not in ("int8", "uint8"):
                errors.append(f"{label} {record['name']} is {record['dtype']}, not int8/uint8")
            if not record["has_valid_affine_quantization"]:
                errors.append(f"{label} {record['name']} has invalid affine quantization metadata")

    fp16_interpreter = None
    if args.fp16_reference:
        if not args.fp16_reference.is_file():
            parser.error(f"FP16 reference not found: {args.fp16_reference}")
        fp16_interpreter = interpreter_class()(model_path=str(args.fp16_reference))
        fp16_interpreter.allocate_tensors()

    torch_metrics = []
    fp16_metrics = []
    for image_path in validation:
        image = load_crop(image_path)
        torch_reference = run_torch(model, image)
        try:
            int8_prediction = run_litert(interpreter, image)
        except Exception as exc:
            report_path = args.report or args.output.with_suffix(".report.json")
            failure_report = {
                "status": "LITERT_INFERENCE_FAILED",
                "runtime_eligible": False,
                "smoke_test": bool(args.smoke_test),
                "error": f"{type(exc).__name__}: {exc}",
                "failed_validation_crop": str(image_path),
                "failed_validation_crop_sha256": sha256_file(image_path),
                "model": str(args.output.resolve()),
                "model_size_bytes": args.output.stat().st_size,
                "model_sha256": sha256_file(args.output),
                "source_checkpoint_sha256": source_hashes["checkpoint"],
                "source_config_sha256": source_hashes["config"],
                "pt2e_capture_api": pt2e_capture_api,
                "module_modes": module_modes,
                "inputs": input_records,
                "outputs": output_records,
                "operator_graph_audit": {
                    "status": graph_audit.get("status"),
                    "operator_count": graph_audit.get("operator_count"),
                    "float_compute_operator_count": graph_audit.get("float_compute_operator_count"),
                    "float_compute_operators": graph_audit.get("float_compute_operators", []),
                    "unsupported_dtype_operator_count": graph_audit.get("unsupported_dtype_operator_count"),
                    "unsupported_dtype_operators": graph_audit.get("unsupported_dtype_operators", []),
                    "errors": graph_audit.get("errors", []),
                },
                "div_operator_diagnostics": collect_div_operator_diagnostics(
                    interpreter, include_runtime_values=True
                ),
            }
            report_path.parent.mkdir(parents=True, exist_ok=True)
            report_path.write_text(
                json.dumps(failure_report, indent=2) + "\n", encoding="utf-8"
            )
            print(json.dumps(failure_report, indent=2))
            raise
        torch_metrics.append(compare_predictions(torch_reference, int8_prediction))
        if fp16_interpreter is not None:
            fp16_prediction = run_litert(fp16_interpreter, image)
            fp16_metrics.append(compare_predictions(fp16_prediction, int8_prediction))

    def aggregate(rows):
        if not rows:
            return None
        # Aggregate all keypoints across all held-out images so P95 is the
        # global joint-error percentile, not a percentile of per-image P95s.
        joint_errors = np.asarray(
            [value for row in rows for value in row["_joint_errors_px"]],
            dtype=np.float32,
        )
        image_means = [float(row["mean_error_px"]) for row in rows]
        image_p95s = [float(row["p95_error_px"]) for row in rows]
        return {
            "joint_count": int(joint_errors.size),
            "image_count": len(rows),
            "max_image_mean_error_px": max(image_means),
            "max_image_p95_error_px": max(image_p95s),
            "mean_error_px": float(np.mean(joint_errors)),
            "median_error_px": float(np.median(joint_errors)),
            "p95_error_px": float(np.percentile(joint_errors, 95)),
            "max_error_px": float(np.max(joint_errors)),
            "joints_within_2px_percent": float(np.mean(joint_errors <= 2.0) * 100.0),
            "joints_within_4px_percent": float(np.mean(joint_errors <= 4.0) * 100.0),
            "simcc_x_argmax_agreement_percent": float(
                np.mean([row["simcc_x_argmax_agreement_percent"] for row in rows])
            ),
            "simcc_y_argmax_agreement_percent": float(
                np.mean([row["simcc_y_argmax_agreement_percent"] for row in rows])
            ),
        }

    torch_parity = aggregate(torch_metrics)
    fp16_parity = aggregate(fp16_metrics)
    parity_errors = parity_gate_errors(
        torch_parity, "PyTorch reference",
        max_mean_error_px=args.max_mean_error_px,
        max_p95_error_px=args.max_p95_error_px,
        min_within_4px_percent=args.min_within_4px_percent,
        max_image_mean_error_px=args.max_image_mean_error_px,
        max_image_p95_error_px=args.max_image_p95_error_px,
        max_joint_error_px=args.max_joint_error_px,
    )
    if fp16_interpreter is not None:
        parity_errors.extend(parity_gate_errors(
            fp16_parity, "FP16 LiteRT reference",
            max_mean_error_px=args.max_mean_error_px,
            max_p95_error_px=args.max_p95_error_px,
            min_within_4px_percent=args.min_within_4px_percent,
            max_image_mean_error_px=args.max_image_mean_error_px,
            max_image_p95_error_px=args.max_image_p95_error_px,
            max_joint_error_px=args.max_joint_error_px,
        ))
    if not args.smoke_test:
        errors.extend(parity_errors)

    import PIL
    import torchao
    checkpoint_path = args.checkpoint
    report = {
        "status": (
            "REJECTED" if errors else
            "SMOKE_ONLY_NOT_FOR_RUNTIME" if args.smoke_test else
            "INT8_IO_FULL_INTEGER_GRAPH_AND_REFERENCE_PARITY_PASS"
        ),
        "smoke_test": bool(args.smoke_test),
        "runtime_eligible": bool(not args.smoke_test and not errors),
        "parity_gate_errors": parity_errors,
        "preprocessing": {
            "input_shape_nchw": EXPECTED_INPUT,
            "source_color_order": "RGB",
            "normalization_mean": list(MEAN),
            "normalization_std": list(STD),
            "resize": "Pillow bilinear from an already-square production hand ROI",
            "crop_contract": "crop generation and rotation must match the Android ROI tracker",
        },
        "checkpoint_load_policy": "PyTorch weights_only=True with a narrow NumPy safe-global allowlist",
        "export_environment": {
            "python": sys.version.split()[0],
            "torch": str(torch.__version__),
            "pt2e_capture_api": pt2e_capture_api,
            "torchao": str(getattr(torchao, "__version__", "unknown")),
            "litert_torch": str(getattr(litert_torch, "__version__", "unknown")),
            "numpy": str(np.__version__),
            "pillow": str(PIL.__version__),
        },
        "parity_thresholds": {
            "max_mean_error_px": args.max_mean_error_px,
            "max_p95_error_px": args.max_p95_error_px,
            "min_within_4px_percent": args.min_within_4px_percent,
            "max_image_mean_error_px": args.max_image_mean_error_px,
            "max_image_p95_error_px": args.max_image_p95_error_px,
            "max_joint_error_px": args.max_joint_error_px,
        },
        "errors": errors,
        "model": str(args.output.resolve()),
        "model_size_bytes": args.output.stat().st_size,
        "model_sha256": sha256_file(args.output),
        "source_config": str(args.config),
        "source_checkpoint": str(args.checkpoint),
        "source_checkpoint_sha256": source_hashes["checkpoint"],
        "source_config_sha256": source_hashes["config"],
        "source_base_runtime_sha256": source_hashes["base_runtime"],
        "dataset_sampling": {
            "seed": args.seed,
            "strategy": "deterministic random sample without replacement; selected paths sorted before inference",
            "calibration_available_count": len(calibration_inventory),
            "validation_available_count": len(validation_inventory),
            "calibration_selected_count": len(calibration_entries),
            "validation_selected_count": len(validation_entries),
            "calibration": manifest_entries(calibration_entries, args.calibration_dir),
            "validation": manifest_entries(validation_entries, args.validation_dir),
        },
        "calibration_count": len(calibration),
        "validation_count": len(validation),
        "calibration_sha256": sorted(calibration_hashes),
        "validation_sha256": sorted(validation_hashes),
        "inputs": input_records,
        "outputs": output_records,
        "operator_graph_audit": graph_audit,
        "parity_vs_pytorch": torch_parity,
        "parity_vs_fp16": fp16_parity,
        "limitations": [
            "Parity is measured against the PyTorch source and optional FP16 model, not ground-truth annotations.",
            "Passing tensor I/O validation does not prove a fully integer internal graph or QNN operator coverage.",
            "QNN HTP and QNN DSP must be attempted separately on the physical target device.",
            *(
                ["This artifact used synthetic smoke-test crops and is NEVER eligible for runtime integration."]
                if args.smoke_test else []
            ),
        ],
    }
    report_path = args.report or args.output.with_suffix(".report.json")
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))
    return 0 if not errors else 2


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as error:
        print(f"ERROR: {error}", file=sys.stderr)
        raise SystemExit(3)
