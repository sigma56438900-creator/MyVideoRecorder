# Third-party notices

## HarmoChrono Voice Lock runtime

The Kotlin streaming implementation in `VoiceLockProcessor.kt` is an Android adaptation of the streaming Voice Lock runtime from **HarmoChrono** by VoVanPhuc.

- Source project: https://github.com/vovanphuc/HarmoChrono
- Source-code license: Apache License 2.0
- Adaptations in this project: Kotlin/Android port, ONNX Runtime integration, microphone enrollment and recording-pipeline integration.
- The original Apache 2.0 license is included in `app/src/main/assets/voice_lock/APACHE-2.0.txt`.

## Pre-trained Voice Lock model

The `tse_16k/model_int8.onnx` model weights are from **VoVanPhuc/HarmoChrono**:

- Model: https://huggingface.co/VoVanPhuc/HarmoChrono
- File: `tse_16k/model_int8.onnx`
- License: **CC BY-NC-SA 4.0** (Attribution-NonCommercial-ShareAlike)
- License text: https://creativecommons.org/licenses/by-nc-sa/4.0/legalcode
- The model is downloaded during CI builds and bundled in the APK. It is intended for non-commercial use only. Any redistribution must preserve attribution and comply with the ShareAlike terms.

The separate `speakers/campp_192.onnx` CAM++ speaker encoder is also from HarmoChrono and is identified by its upstream project as Apache-2.0.

No raw enrollment recording is sent to a server. The app computes the speaker embedding locally. The app must provide a clear way to delete the locally stored embedding.
