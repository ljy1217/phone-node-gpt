#!/usr/bin/env python3
"""Local RPC fixture smoke test for create_snapshot.py; sends no external requests."""
import csv, http.server, json, os, socketserver, subprocess, sys, tempfile, threading
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
VOTE='Vote111111111111111111111111111111111111111'
AUTH='11111111111111111111111111111111'
class Handler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        req=json.loads(self.rfile.read(int(self.headers['Content-Length'])));m=req['method']
        if m=='getEpochInfo':v={'epoch':42}
        elif m=='getGenesisHash':v='test-genesis'
        elif m=='getVoteAccounts':v={'current':[{'votePubkey':VOTE,'activatedStake':1000}],'delinquent':[]}
        else:v=None
        b=json.dumps({'jsonrpc':'2.0','id':1,'result':v}).encode();self.send_response(200);self.send_header('Content-Length',str(len(b)));self.end_headers();self.wfile.write(b)
    def log_message(self,*args):pass
class Server(socketserver.ThreadingMixIn,http.server.HTTPServer):daemon_threads=True
servers=[]
try:
    for _ in range(2):
        s=Server(('0.0.0.0',0),Handler);threading.Thread(target=s.serve_forever,daemon=True).start();servers.append(s)
    with tempfile.TemporaryDirectory() as d:
        p=Path(d); amap=p/'authority.csv';out=p/'snapshot.json'
        with amap.open('w',newline='') as f:
            w=csv.DictWriter(f,fieldnames=['voteAccount','authorityPubkey']);w.writeheader();w.writerow({'voteAccount':VOTE,'authorityPubkey':AUTH})
        args=[sys.executable,str(ROOT/'tools/create_snapshot.py'),'--rpc-a',f'http://localhost:{servers[0].server_port}','--rpc-b',f'http://127.0.0.1:{servers[1].server_port}','--authority-map',str(amap),'--output',str(out),'--confirm-first-time-trust']
        proc=subprocess.run(args,capture_output=True,text=True,check=True);snap=json.loads(out.read_text())
        assert snap['epoch']==42 and snap['chainIdentifier']=='test-genesis' and len(snap['members'])==1
        assert snap['humanReviewed'] is False and len(snap['snapshotHash'])==64
        print(json.dumps({'status':'pass','epoch':snap['epoch'],'chainIdentifier':snap['chainIdentifier'],'members':len(snap['members']),'humanReviewed':snap['humanReviewed']}))
finally:
    for s in servers:s.shutdown();s.server_close()
