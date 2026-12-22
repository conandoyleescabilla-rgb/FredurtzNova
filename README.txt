FREDURTZ x NOVA — 100% OFFLINE ANDROID AI APK
=============================================

1. MAIN MODEL (.gguf)
- Gumamit ng text .gguf model (recommended para sa 4GB-8GB RAM:
  1.5B hanggang 4B, Q4_K_M).
- 1 active model lang ang naka-load para tipid sa RAM.
- Auto-detect ang chat template mula sa .gguf metadata at built-in
  ang balanced sampling defaults (walang hidden rules).

2. BUTTONS
- Import : Pumili/magpalit ng .gguf sa phone (direct fd read).
- Load   : I-load ang napiling .gguf (may RAM safety check).
- Stop   : Ihinto ang kasalukuyang sagot agad.
- System Command Persona : Mag-set ng sariling role/persona ng AI.
- + File : Mag-attach ng .txt, .pdf, .docx, o .csv documents.

3. OPTIONAL VISION ADDON (mmproj*.gguf)
- Hindi nakakabasa ng larawan ang normal na text-only .gguf.
- Kung gagamit ng Vision, kailangang MATCHING pair ang model at mmproj
  (hal. SmolVLM .gguf + SmolVLM mmproj .gguf; Qwen2-VL + Qwen2-VL mmproj).
- Naka-hook na ang Import Vision UI/storage; susunod na phase ang
  native mtmd image decoding kapag napili na ang eksaktong VLM pair.

4. PRIVACY
- Zero INTERNET permission sa AndroidManifest.xml.