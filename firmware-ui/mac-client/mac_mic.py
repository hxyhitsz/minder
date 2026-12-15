#!/usr/bin/env python3
"""
Chain Captain 的 Mac 端客户端（BLE 中央设备）。

作用：把板子当成 Mac 的无线麦克风。
  - 连上后自报 "MAC"，板子屏幕会显示当前目标是 MAC
  - 板子上的 OK 键 → 这里开始/停止收音频
  - 收到一段完整音频后写成 WAV，可选调用 DeepSeek ASR 出文字

依赖：
  pip install bleak

用法：
  python3 mac_mic.py                    # 常驻，跟着板子的 OK 键录音
  python3 mac_mic.py --seconds 5        # 自测：连上就录 5 秒，然后转写
  python3 mac_mic.py --to-device "BlackHole 2ch" --always
                                        # 把板子当系统麦克风：音频灌进 BlackHole，
                                        # 微信输入法等 App 选 BlackHole 2ch 即可
  DEEPSEEK_API_KEY=sk-xxx python3 mac_mic.py --asr

协议（与固件一致）：
  Service 6d69632d-0001-4d35-5354-414700000000
  Audio   …0001  Notify   [seq][len][codec][flags][pred_lo][pred_hi][index][rsv] + ADPCM
  Control …0002  Write    0x01 start / 0x02 stop / 0x20 hello "<name>"
                          0x05 set_time(4B) / 0x06 queue_ack / 0x08 replay
  Event   …0004  Notify   [type][id]，type=1 按键 / 3 队列条目 / 4 补发开始 / 5 补发结束
  Text    …0005  Write    （手机端用，这里不用）
"""

import argparse
import asyncio
import os
import struct
import sys
import time
import wave

try:
    from bleak import BleakClient, BleakScanner
except ImportError:
    sys.exit("需要 bleak：pip install bleak")

SVC = "6d69632d-0001-4d35-5354-414700000000"
CH_AUDIO = "6d69632d-0001-4d35-5354-414700000001"
CH_CTRL = "6d69632d-0001-4d35-5354-414700000002"
CH_EVENT = "6d69632d-0001-4d35-5354-414700000004"

CMD_START, CMD_STOP, CMD_HELLO = 0x01, 0x02, 0x20
CMD_SET_TIME, CMD_QUEUE_ACK, CMD_QUEUE_DELETE, CMD_QUEUE_REPLAY = 0x05, 0x06, 0x07, 0x08
EVT_BUTTON = 0x01
EVT_QUEUE_ITEM, EVT_REPLAY_BEGIN, EVT_REPLAY_END = 0x03, 0x04, 0x05
AUDIO_FLAG_REPLAY = 0x02

SAMPLE_RATE = 16000
FRAME_SAMPLES = 320

# ---------------- IMA ADPCM ----------------
STEP = [
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
    34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
    157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
    724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
    3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493,
    10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
]
INDEX_TABLE = [-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8]


def adpcm_decode(payload: bytes, pred: int, index: int) -> list:
    out = []
    for byte in payload:
        for nib in (byte & 0x0F, byte >> 4):
            step = STEP[index]
            diff = step >> 3
            if nib & 1:
                diff += step >> 2
            if nib & 2:
                diff += step >> 1
            if nib & 4:
                diff += step
            pred += -diff if nib & 8 else diff
            pred = max(-32768, min(32767, pred))
            index = max(0, min(88, index + INDEX_TABLE[nib & 7]))
            out.append(pred)
    return out


# ---------------- ASR ----------------
def transcribe(wav_path: str) -> str:
    """调 DeepSeek ASR（和手机端同一个接口）。"""
    key = os.environ.get("DEEPSEEK_API_KEY", "")
    if not key:
        return "(未设置 DEEPSEEK_API_KEY，跳过转写)"
    import urllib.request
    import uuid

    boundary = "----ChainMic" + uuid.uuid4().hex
    with open(wav_path, "rb") as f:
        audio = f.read()
    body = (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="file"; filename="{os.path.basename(wav_path)}"\r\n'
        f"Content-Type: audio/wav\r\n\r\n"
    ).encode() + audio + f"\r\n--{boundary}--\r\n".encode()

    req = urllib.request.Request(
        "https://api.deepseek.com/v1/tools/asr",
        data=body,
        headers={
            "Content-Type": f"multipart/form-data; boundary={boundary}",
            "Authorization": f"Bearer {key}",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=180) as r:
            import json
            data = json.loads(r.read().decode())
            return data.get("text") or data.get("result", {}).get("text", "") or str(data)[:200]
    except Exception as e:
        return f"(ASR 失败: {e})"


# ---------------- 灌进虚拟声卡（BlackHole） ----------------
class DeviceSink:
    """把解码出来的 16k 单声道 PCM 实时写进指定音频设备（比如 BlackHole 2ch）。"""

    def __init__(self, name: str):
        import sounddevice as sd
        self.sd = sd
        self.name = name
        self.queue = []
        self.lock = __import__("threading").Lock()

        dev = self._find(name)
        info = sd.query_devices(dev)
        self.rate = int(info["default_samplerate"]) or 48000
        self.stream = sd.OutputStream(
            device=dev, channels=2, samplerate=self.rate, dtype="int16",
            blocksize=int(self.rate * 0.02), callback=self._callback,
        )
        self.stream.start()
        print(f"音频转接：{info['name']} @ {self.rate}Hz")

    def _find(self, name: str):
        devs = self.sd.query_devices()
        for i, d in enumerate(devs):
            if name.lower() in d["name"].lower() and d["max_output_channels"] > 0:
                return i
        raise SystemExit(f"找不到输出设备 '{name}'，可用：\n" +
                         "\n".join(f"  {d['name']}" for d in devs
                                    if d["max_output_channels"] > 0))

    def push(self, samples):
        with self.lock:
            self.queue.extend(samples)
            # 别让延迟无限涨
            cap = self.rate * 2
            if len(self.queue) > cap:
                del self.queue[:len(self.queue) - cap]

    def _callback(self, outdata, frames, time_info, status):
        need = frames * SAMPLE_RATE // self.rate + 2
        with self.lock:
            chunk = self.queue[:need]
            self.queue = self.queue[need:]
        # 16k -> 设备采样率的线性插值，再复制到两声道
        if not chunk:
            outdata[:] = 0
            return
        for i in range(frames):
            pos = i * SAMPLE_RATE / self.rate
            lo = int(pos)
            if lo + 1 < len(chunk):
                v = int(chunk[lo] + (chunk[lo + 1] - chunk[lo]) * (pos - lo))
            elif chunk:
                v = chunk[min(lo, len(chunk) - 1)]
            else:
                v = 0
            outdata[i][0] = v
            outdata[i][1] = v

    def close(self):
        try:
            self.stream.stop()
            self.stream.close()
        except Exception:
            pass


# ---------------- 主逻辑 ----------------
class MacMic:
    def __init__(self, asr: bool, verbose: bool = False, to_device: str = "", always: bool = False,
                 queue: bool = False):
        self.verbose = verbose
        self.always = always
        self.queue = queue
        self.sink = DeviceSink(to_device) if to_device else None
        self.asr = asr
        self.client = None
        self.recording = False
        self.pcm = []
        self.last_frame_ts = 0
        self.got_frames = 0
        # 队列补发：板子把没发出去的录音一条条送过来
        self.replay_pcm = []
        self.replay_meta = None
        self.replay_idx = -1
        self.replay_frames = 0

    async def send(self, payload: bytes):
        """写 Control 特征，出错时打印具体原因而不是抛一堆栈。"""
        try:
            await self.client.write_gatt_char(CH_CTRL, payload, response=True)
            return True
        except Exception as e:
            print(f"写 Control 失败：{e!r}")
            return False

    async def dump_gatt(self):
        """连上后列一遍服务和特征，方便确认 UUID 对不对。"""
        try:
            for svc in self.client.services:
                print(f"  service {svc.uuid}")
                for ch in svc.characteristics:
                    print(f"    char {ch.uuid}  {ch.properties}")
        except Exception as e:
            print("  列服务失败：", e)

    async def find(self):
        print("扫描板子…")

        def by_uuid(d, ad):
            return SVC in [str(u).lower() for u in (ad.service_uuids or [])]

        def by_name(d, ad):
            n = (d.name or (ad.local_name if ad else "") or "").lower()
            return "chaincaptain" in n or "chain-mic" in n

        for label, flt, timeout in (("服务 UUID", by_uuid, 12), ("设备名", by_name, 12)):
            try:
                dev = await BleakScanner.find_device_by_filter(flt, timeout=timeout)
            except Exception as e:
                print(f"  {label} 扫描异常：{e}")
                dev = None
            if dev is not None:
                print(f"找到 {dev.name or dev.address}（按{label}匹配）")
                return dev
            print(f"  按{label}没找到")

        # 两条都失败时，把附近设备列出来方便排查
        print("附近的 BLE 设备：")
        try:
            found = await BleakScanner.discover(timeout=6, return_adv=True)
            for dev, adv in list(found.values())[:12]:
                print(f"  {dev.name or '(无名)'}  {dev.address}  {adv.service_uuids or ''}")
        except Exception as e:
            print("  列不出来：", e)
        return None

    async def run(self, seconds: float):
        dev = await self.find()
        if dev is None:
            return 1

        async with BleakClient(dev, timeout=20) as client:
            self.client = client
            print("已连接，订阅通知…")
            await client.start_notify(CH_AUDIO, self.on_audio)
            await client.start_notify(CH_EVENT, self.on_event)
            await asyncio.sleep(0.3)
            if self.verbose:
                await self.dump_gatt()
            if not await self.send(bytes([CMD_HELLO]) + b"MAC"):
                return 2
            print("已自报名字：MAC")
            now = int(time.time())
            await self.send(bytes([CMD_SET_TIME]) + struct.pack("<I", now))
            if self.queue:
                # 只有加了 --queue 才声明能收回溯，否则板子不会往这边灌补发音频
                await self.send(bytes([CMD_QUEUE_ACK]))
                print("已同步时间 + 声明支持队列补发（--queue）")
            else:
                print("已同步时间（未开启队列补发，加 --queue 才收）")

            if self.always:
                print("常开模式：音频持续送进转接设备，Ctrl-C 结束")
                await self.send(bytes([CMD_START]))
                while True:
                    await asyncio.sleep(1)
                    if self.recording and time.time() - self.last_frame_ts > 5:
                        print("5 秒没收到音频，重新请求一次")
                        await self.send(bytes([CMD_START]))

            if seconds > 0:
                print(f"自测模式：录 {seconds} 秒")
                if not await self.send(bytes([CMD_START])):
                    return 3
                await asyncio.sleep(seconds)
                await self.send(bytes([CMD_STOP]))
                await asyncio.sleep(0.5)
                self.save()
            else:
                print("等待板子 OK 键… (Ctrl-C 退出)")
                while True:
                    await asyncio.sleep(1)
                    # 目标被切走后收不到音频，3 秒自动收尾
                    if self.recording and time.time() - self.last_frame_ts > 3:
                        print("3 秒没收到音频（可能目标被切走），停止本段")
                        self.stop()
        return 0

    # --- 回调 ---
    def on_audio(self, _ch, data: bytearray):
        if len(data) < 8:
            return
        seq, length, codec = data[0], data[1], data[2]
        flags = data[3]
        pred = struct.unpack_from("<h", data, 4)[0]
        index = data[6]
        payload = bytes(data[8:8 + length])
        if codec != 1:
            return
        if flags & AUDIO_FLAG_REPLAY:
            self.on_replay_frame(pred, index, payload)
            return
        if not self.recording:
            self.recording = True
            self.pcm = []
            print(f"开始收音频 (seq={seq})")
        pcm = adpcm_decode(payload, pred, index)
        self.pcm.extend(pcm)
        if self.sink is not None:
            self.sink.push(pcm)
        self.got_frames += 1
        self.last_frame_ts = time.time()

    # --- 队列补发 ---
    def on_replay_frame(self, pred: int, index: int, payload: bytes):
        if self.replay_meta is None:
            self.replay_meta = {"started": time.time()}
        self.replay_pcm.extend(adpcm_decode(payload, pred, index))
        self.replay_frames += 1

    def on_event(self, _ch, data: bytearray):
        if len(data) < 1:
            return
        if data[0] == EVT_QUEUE_ITEM and len(data) >= 9:
            idx, total = data[1], data[2]
            dur = struct.unpack_from("<H", data, 3)[0]
            epoch = struct.unpack_from("<I", data, 5)[0]
            when = time.strftime("%H:%M:%S", time.localtime(epoch)) if epoch else "时间未知"
            print(f"\n[队列] 来了一条：#{idx} 时长 {dur}s 录制于 {when}（队列里还有 {total} 条）")
            self.replay_pcm = []
            self.replay_frames = 0
            self.replay_idx = idx
            self.replay_meta = None
            return
        if data[0] == EVT_REPLAY_BEGIN:
            print("[队列] 开始接收…")
            return
        if data[0] == EVT_REPLAY_END:
            self.save_replay()
            return
        if len(data) >= 2 and data[0] == EVT_BUTTON and data[1] == 0:
            asyncio.create_task(self.toggle())

    def save_replay(self):
        if not self.replay_pcm:
            print("[队列] 这一条没收到音频")
            self.replay_meta = None
            return
        stamp = ""
        if self.replay_meta is not None:
            stamp = time.strftime("_%H%M%S", time.localtime(self.replay_meta["started"]))
        name = time.strftime("queued_%Y%m%d") + stamp + f"_{self.replay_idx}.wav"
        with wave.open(name, "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(SAMPLE_RATE)
            w.writeframes(struct.pack(f"<{len(self.replay_pcm)}h", *self.replay_pcm))
        dur = len(self.replay_pcm) / SAMPLE_RATE
        print(f"[队列] 保存 {name}（{dur:.2f}s，{self.replay_frames} 帧）")
        self.replay_pcm = []
        self.replay_meta = None
        if self.asr:
            print("转写中…")
            print("结果:", transcribe(name))

    async def toggle(self):
        if self.recording:
            await self.send(bytes([CMD_STOP]))
            self.stop()
        else:
            self.got_frames = 0
            if await self.send(bytes([CMD_START])):
                print("板子 OK → 开始录音")

    def stop(self):
        self.recording = False
        self.save()

    def save(self):
        if not self.pcm:
            print("这段没有音频")
            return
        name = time.strftime("macmic_%Y%m%d_%H%M%S.wav")
        with wave.open(name, "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(SAMPLE_RATE)
            w.writeframes(struct.pack(f"<{len(self.pcm)}h", *self.pcm))
        dur = len(self.pcm) / SAMPLE_RATE
        print(f"保存 {name}（{dur:.2f}s，{self.got_frames} 帧）")
        self.pcm = []
        if self.asr:
            print("转写中…")
            print("结果:", transcribe(name))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--seconds", type=float, default=0, help=">0 时连上就录这么久（自测）")
    ap.add_argument("--asr", action="store_true", help="录完调 DeepSeek ASR")
    ap.add_argument("--verbose", action="store_true", help="连上后打印服务/特征")
    ap.add_argument("--to-device", default="",
                    help='把音频实时灌进某个输出设备（如 "BlackHole 2ch"）')
    ap.add_argument("--always", action="store_true", help="连上就持续推流（配合 --to-device 当系统麦克风）")
    ap.add_argument("--queue", action="store_true",
                    help="接收板子补发的离线录音（默认关：手机端才是主力）")
    args = ap.parse_args()
    try:
        asyncio.run(MacMic(args.asr, args.verbose, args.to_device, args.always,
                           args.queue).run(args.seconds))
    except KeyboardInterrupt:
        print("\n退出")


if __name__ == "__main__":
    main()
