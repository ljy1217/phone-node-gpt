#!/usr/bin/env python3
"""Supplemental check for captured devnet vectors; requires Python cryptography."""
import base64, glob, json, os, struct
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
ALPHABET='123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz'
VOTE='Vote111111111111111111111111111111111111111'
SUPPORTED={2,6,8,9,12,13,14,15}
def b58(s):
 n=0
 for c in s:n=n*58+ALPHABET.index(c)
 return b'\0'*(len(s)-len(s.lstrip('1')))+(n.to_bytes((n.bit_length()+7)//8,'big') if n else b'')
def short(b,p):
 n=shift=0
 while True:
  z=b[p];p+=1;n|=(z&127)<<shift
  if z<128:return n,p
  shift+=7

def main():
 files=sorted(glob.glob(os.path.join(os.path.dirname(__file__),'../test-vectors/real/vote-*.json')))
 assert len(files)>=20, f'need 20 real vectors, got {len(files)}'
 counts={}; valid=0
 for f in files:
  o=json.load(open(f));assert o['sourceRpc']=='https://api.devnet.solana.com';assert o['executionStatus']=='success';assert o.get('executionError') is None
  raw=base64.b64decode(o['rawTransactionBase64']);n,p=short(raw,0);sigs=[raw[p+i*64:p+(i+1)*64] for i in range(n)];p+=n*64;msg=raw[p:]
  required=msg[0];assert required&128==0;p0=3;nk,p0=short(msg,p0);keys=[msg[p0+i*32:p0+(i+1)*32] for i in range(nk)];p0+=nk*32+32;ni,p0=short(msg,p0);found=[]
  for _ in range(ni):
   pi=msg[p0];p0+=1;na,p0=short(msg,p0);accounts=list(msg[p0:p0+na]);p0+=na;nd,p0=short(msg,p0);data=msg[p0:p0+nd];p0+=nd
   if keys[pi]==b58(VOTE) and len(data)>=4:
    disc=struct.unpack('<I',data[:4])[0]
    if disc in SUPPORTED:
     found.append(disc);authority=accounts[1];Ed25519PublicKey.from_public_bytes(keys[authority]).verify(sigs[authority],msg);valid+=1
  assert found, f'no vote-program instruction: {f}'
  for d in found:counts[d]=counts.get(d,0)+1
 assert valid>=20
 print(json.dumps({'realTransactions':len(files),'validOriginalMessageAuthoritySignatures':valid,'successfulExecutionTransactions':len(files),'instructionDiscriminants':counts},sort_keys=True))
if __name__=='__main__':main()
