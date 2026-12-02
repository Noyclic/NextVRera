# RTMPose-M Hand source model

The INT8 work must start from the original MMPose **RTMPose-M Hand** checkpoint
(trained on the Hand5 dataset), not from
the already-converted FP16 TFLite file.

## Pinned upstream artifacts

- MMPose config:
  `configs/hand_2d_keypoint/rtmpose/hand5/rtmpose-m_8xb256-210e_hand5-256x256.py`
- Pose checkpoint:
  `https://download.openmmlab.com/mmpose/v1/projects/rtmposev1/rtmpose-m_simcc-hand5_pt-aic-coco_210e-256x256-74fb594_20230320.pth`
- Optional full-frame hand detector (not part of the pose checkpoint):
  `https://download.openmmlab.com/mmpose/v1/projects/rtmposev1/rtmdet_nano_8xb32-300e_hand-267f9c8f.pth`
- Detector config:
  `demo/mmdetection_cfg/rtmdet_nano_320-8xb32_hand.py`
- Upstream project: OpenMMLab MMPose, Apache-2.0.

The `rtmpose-m` portion identifies the M-sized RTMPose architecture; `hand5`
identifies the hand training dataset/configuration. This is the M Hand model we
intend to quantize, not a separate smaller “Hand5” architecture.

The official Hand5 config combines five public hand-keypoint sources:
- COCO-WholeBody-Hand
- OneHand10K
- FreiHand2d
- RHD2d
- Halpe

The MMPose model zoo reports upstream FP32 model metrics of PCK@0.2 = 0.964,
AUC = 0.839 and EPE = 5.06 on its Hand5 evaluation. These are source-model
benchmark figures, not INT8 results and not measurements on the Redmi Note 13.
See the [official MMPose hand model zoo](https://mmpose.readthedocs.io/en/latest/model_zoo/hand_2d_keypoint.html)
and [Hand5 config](https://github.com/open-mmlab/mmpose/blob/main/configs/hand_2d_keypoint/rtmpose/hand5/rtmpose-m_8xb256-210e_hand5-256x256.py).

The config defines a 256x256 input, RGB conversion, ImageNet mean/std
(`[123.675, 116.28, 103.53]` / `[58.395, 57.12, 57.375]`) and SimCC split
ratio 2. The exporter expects an already-square ROI from the runtime cropper;
it does not recreate MMPose's original detector/bounding-box affine pipeline.
Calibration and held-out crops must therefore be produced with the same crop
and rotation policy that the Android tracker will use.

These paths are the official MMPose hand demo artifacts. Keep the detector and
top-down pose model separate: the 21-point RTMPose pose network accepts one
256x256 hand crop; it is not a full-frame hand detector.

## Calibration requirements

Use representative, consented hand-crop images with the exact production
preprocessing (RGB, 256x256, MMPose channel mean/std). Calibration must include:
- left and right hands, different skin tones and lighting;
- open palm, fist, pinch, pointing and crossed fingers;
- near/far crops, partial occlusion, motion blur and background clutter;
- the full range of crop scales expected from the runtime ROI tracker.

Do not use the test/parity set for calibration. Record the dataset source,
license/consent, crop-generation code and SHA-256 manifest. Do not commit
private user camera frames to the repository.

## Quantization acceptance

A real INT8 candidate must be produced from the source checkpoint with a
documented converter/export path and representative dataset. Preserve the
SimCC output contract. Compare FP32/PyTorch reference, existing FP16 LiteRT,
and INT8 output on a held-out set. Report:
- per-keypoint Euclidean error in input pixels and source-image pixels;
- mean / median / P95 / maximum error;
- percentage of hands with all 21 keypoints within 2 px and 4 px;
- argmax-bin agreement for X and Y;
- failure rates on occlusion, blur, left/right and gesture subsets.

The INT8 artifact is not accepted on tensor shapes alone. Do not convert an
existing FP16 TFLite file by relabeling or by a second lossy conversion without
a measured parity report.
