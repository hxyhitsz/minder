#!/usr/bin/env python3
"""把 iCloud 的 dataless（占位符）文件全部物化到本地。只读不删。"""
import os, sys, time, json
from concurrent.futures import ThreadPoolExecutor, as_completed

SF_DATALESS = 0x40000000
ROOTS = [os.path.expanduser("~/Desktop"), os.path.expanduser("~/Documents")]
LOG = "/tmp/icloud_materialize.log"
SUMMARY = "/tmp/icloud_materialize_summary.json"

def log(msg):
    line = f"[{time.strftime('%H:%M:%S')}] {msg}"
    print(line, flush=True)
    with open(LOG, "a") as fh:
        fh.write(line + "\n")

def collect():
    todo = []
    for root in ROOTS:
        for r, _, files in os.walk(root):
            for f in files:
                p = os.path.join(r, f)
                try:
                    st = os.stat(p)
                except OSError:
                    continue
                if st.st_flags & SF_DATALESS:
                    todo.append((p, st.st_size))
    return todo

def fetch(item):
    p, size = item
    try:
        with open(p, "rb") as fh:
            while fh.read(4 * 1024 * 1024):
                pass
        return (p, size, None)
    except Exception as e:
        return (p, size, repr(e))

def main():
    open(LOG, "w").close()
    log("开始扫描占位符…")
    todo = collect()
    total = sum(s for _, s in todo)
    log(f"待下载 {len(todo)} 个文件，共 {total/1024**3:.2f} GiB")

    done = failed = 0
    done_bytes = 0
    failures = []
    start = time.time()

    with ThreadPoolExecutor(max_workers=6) as ex:
        futs = {ex.submit(fetch, it): it for it in todo}
        for i, fut in enumerate(as_completed(futs), 1):
            p, size, err = fut.result()
            if err:
                failed += 1
                failures.append({"path": p, "error": err})
            else:
                done += 1
                done_bytes += size
            if i % 100 == 0 or i == len(todo):
                el = time.time() - start
                rate = done_bytes / el / 1024**2 if el else 0
                log(f"进度 {i}/{len(todo)}  成功 {done} 失败 {failed}  "
                    f"{done_bytes/1024**3:.2f} GiB  {rate:.1f} MB/s  用时 {el/60:.1f} 分")

    remaining = collect()
    summary = {
        "total": len(todo),
        "done": done,
        "failed": failed,
        "bytes": done_bytes,
        "seconds": round(time.time() - start, 1),
        "remaining_dataless": len(remaining),
        "failures": failures[:50],
    }
    with open(SUMMARY, "w") as fh:
        json.dump(summary, fh, ensure_ascii=False, indent=2)
    log(f"结束：成功 {done}，失败 {failed}，残留占位符 {len(remaining)}")
    if remaining:
        log("残留示例：" + ", ".join(p for p, _ in remaining[:5]))

if __name__ == "__main__":
    main()
