#!/usr/bin/env python3
"""Explicit one-job CUPS print submission; no auto-retry or physical-output claim."""
import argparse
import hashlib
import json
import os
import pathlib
import shutil
import subprocess
import time
import tempfile
import urllib.request
import urllib.parse

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):
        return None

def check_printer(printer):
    """Verify CUPS tooling and queue exist BEFORE claiming the job.

    Claiming first and discovering a missing printer afterwards leaves the
    job stuck in CLAIMED until manual recovery.
    """
    if not shutil.which("lp") or not shutil.which("lpstat"):
        raise SystemExit("CUPS lp/lpstat not found; install cups-client before claiming print jobs.")
    try:
        result=subprocess.run(["lpstat","-p",printer],timeout=10,
                              stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    except Exception:
        raise SystemExit("Cannot query CUPS queue; job not claimed.")
    if result.returncode!=0:
        raise SystemExit("CUPS queue not found: "+printer+"; job not claimed.")

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--job",type=int,required=True)
    parser.add_argument("--printer",required=True,help="Configured CUPS queue name")
    args=parser.parse_args()
    base=os.environ.get("FAHUO_PRINT_API_BASE","").rstrip("/")
    token=os.environ.get("FAHUO_PRINT_ACCESS_TOKEN","")
    uri=urllib.parse.urlsplit(base)
    if uri.scheme!="https" or not uri.hostname or uri.username or uri.password or uri.query or uri.fragment or not base.endswith("/api/v1") or not token or args.job<1:
        raise SystemExit("Configure HTTPS API base ending /api/v1 and authorized staff token")
    if not args.printer or args.printer.startswith("-"):
        raise SystemExit("Invalid CUPS queue")
    check_printer(args.printer)
    opener=urllib.request.build_opener(NoRedirect())
    path=f"/admin/logistics/cloud/{args.job}"
    def call(suffix,body=None,raw=False):
        req=urllib.request.Request(base+path+suffix,data=None if body is None else json.dumps(body).encode(),headers={"Authorization":"Bearer "+token,"Content-Type":"application/json"})
        with opener.open(req,timeout=20) as response:
            data=response.read(2*1024*1024+1)
            if len(data)>2*1024*1024: raise RuntimeError("response too large")
            if raw:
                if response.headers.get_content_type()!="application/octet-stream": raise RuntimeError("not label attachment")
                return data
        result=json.loads(data)
        if result.get("code")!="SUCCESS": raise RuntimeError("request failed")
        return result["data"]
    def finish(status,note):
        # Only the result write-back may be retried (identical payload, so
        # the server treats it idempotently). Never re-claim or re-run lp:
        # a second physical print is exactly what UNKNOWN recovery avoids.
        last=None
        for attempt in range(3):
            try:
                return call("/finish",{"status":status,"note":note})
            except Exception as ex:
                last=ex
                if attempt<2:
                    time.sleep(2*(attempt+1))
        raise last
    try:
        job=call("/claim",{})
    except Exception:
        raise SystemExit("Claim failed or uncertain. Inspect server task; never auto-retry.")
    try:
        pdf=call("/pdf",raw=True)
        if hashlib.sha256(pdf).hexdigest()!=job["labelSha256"] or not pdf.startswith(b"%PDF-"):
            raise RuntimeError("label digest mismatch")
        with tempfile.TemporaryDirectory(prefix="fahuo-print-") as tmp:
            target=pathlib.Path(tmp)/"label.pdf"
            target.write_bytes(pdf)
            os.chmod(target,0o600)
            subprocess.run(["lp","-d",args.printer,str(target)],check=True,timeout=30,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    except Exception:
        try: finish("UNKNOWN","代理执行结果未知，需人工核实")
        except Exception: pass
        raise SystemExit("Print outcome unknown; inspect spool and task before reprinting.")
    try: finish("SUBMITTED","CUPS已接受提交，实际纸质输出待核实")
    except Exception: raise SystemExit("Spool accepted but acknowledgement uncertain; do not reprint.")
    print("Submitted to CUPS; verify physical output.")
if __name__=="__main__":
    main()
