"""Replace only the zombie attribute row with CN057 Z01 and add its models."""
import argparse
from pathlib import Path
import struct
import sys
import json


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("client",type=Path);p.add_argument("national",type=Path)
    p.add_argument("output",type=Path);p.add_argument("--codec-dir",type=Path,action="append",required=True)
    p.add_argument("--install",action="store_true");a=p.parse_args()
    sys.path.extend(str(x) for x in a.codec_dir)
    from idd_codec import parse_idx,parse_idx_raw,read_asset,decrypt_idd,encrypt_idd,compute_idd_crc,write_idx
    from legacy_sprite_codec import convert_sprite,frame_from_sprite
    idx=parse_idx(a.client/"fx.idx");src=parse_idx(a.national/"fx.idx")
    magic,flag,raw_idx=parse_idx_raw(a.client/"fx.idx")
    def plain(root,index,name):
        e=index[name];b=read_asset("fx",e,root)
        return decrypt_idd(b,e["flags"]) if e["flags"] else b
    def attrs(data):
        rows=[];o=0
        while o+4<=len(data):
            start=o;n=struct.unpack_from("<I",data,o)[0];o+=4
            if n==0:break
            name=data[o:o+n].decode("ascii");o+=n
            values=struct.unpack_from("<10i",data,o);o+=40
            rows.append((name,values,data[start:o]))
        assert not any(data[o:]);return rows
    old_attr=plain(a.client,idx,"Attr/BomberAttr");rows=attrs(old_attr)
    official=next(row for row in attrs(plain(a.national,src,"Attr/BomberAttr")) if row[0]=="Character/Z01")
    assert len(rows)==32 and rows[30][0] in ("Character/C23","Character/Z01") and rows[30][1][0]==4
    if rows[30][0]=="Character/Z01":print("Official zombie model already installed");return
    new_attr=b"".join(official[2] if i==30 else row[2] for i,row in enumerate(rows))
    assert len(new_attr)==len(old_attr)
    assert all(new_attr[i*57:(i+1)*57]==old_attr[i*57:(i+1)*57] for i in range(32) if i!=30)
    def models(root,index):
        b=plain(root,index,"ObjectTable/ObjectTable");n=struct.unpack_from("<I",b)[0];o=4;found=[]
        for _ in range(n):
            size=struct.unpack_from("<I",b,o)[0];o+=4;name=b[o:o+size];o+=size
            offset=struct.unpack_from("<I",b,o)[0];o+=4;found.append((name,offset))
        offsets=sorted({x for _,x in found if x!=0xffffffff});ends=dict(zip(offsets,offsets[1:]+[len(b)]))
        return {name:(None if off==0xffffffff else b[off:ends[off]]) for name,off in found}
    old_models=models(a.client,idx);merged=dict(old_models)
    added={name:payload for name,payload in models(a.national,src).items() if name.startswith(b"Character/Z01")}
    assert len(added)==3
    for name,payload in added.items():
        assert name not in merged;merged[name]=payload
    header_size=4+sum(8+len(n) for n in merged)
    header=bytearray(struct.pack("<I",len(merged)));body=bytearray()
    for name,payload in merged.items():
        header+=struct.pack("<I",len(name))+name+struct.pack("<I",0xffffffff if payload is None else header_size+len(body))
        if payload is not None:body+=payload
    assert list(merged)[:len(old_models)]==list(old_models),"Never change map object indexes"
    payloads={"Attr/BomberAttr":new_attr,"ObjectTable/ObjectTable":bytes(header+body)}
    sprites=[n for n in src if n.startswith("Character/Z01")]
    assert len(sprites)==13
    for name in sprites:
        assert name not in idx
        payloads[name]=convert_sprite(read_asset("fx",src[name],a.national))[0]
        nf,_,np,_=struct.unpack_from("<4I",payloads[name])
        first=struct.unpack_from("<12i",payloads[name],16+8*np)
        if first[6]>first[4] and first[7]>first[5]:frame_from_sprite(payloads[name])
    a.output.mkdir(parents=True,exist_ok=True)
    for name,payload in payloads.items():(a.output/(name.replace("/","_")+".bin")).write_bytes(payload)
    manifest=dict(attributeSlot=30,oldModel=rows[30][0],newModel=official[0],models=len(added),sprites=len(sprites),runtimeVerified=False)
    if a.install:
        backup=a.output/"fx.idx.before"
        if backup.exists():raise ValueError("Choose a fresh backup directory")
        backup.write_bytes((a.client/"fx.idx").read_bytes())
        offset=(a.client/"fx.idd").stat().st_size;append=bytearray();changes={}
        for name,payload in payloads.items():
            e=dict(idx.get(name) or src[name])
            if e["flags"]:
                payload+=bytes((-len(payload))%4)
                e["crc"]=compute_idd_crc(e["flags"],payload);encoded=encrypt_idd(payload,e["flags"])
                assert decrypt_idd(encoded,e["flags"])==payload
            else:encoded=payload
            e.update(off=offset+len(append),size=len(encoded));append+=encoded;changes[name]=e
        with (a.client/"fx.idd").open("ab") as f:f.write(append)
        # Preserve original raw index names, including non-ASCII entries.
        entries=[]
        for name,off,size,fl,crc in raw_idx:
            e=changes.pop(name.decode("cp949"),None)
            entries.append((name,e["off"],e["size"],e["flags"],e["crc"]) if e else (name,off,size,fl,crc))
        entries.extend((name,e["off"],e["size"],e["flags"],e["crc"]) for name,e in changes.items())
        (a.client/"fx.idx").write_bytes(write_idx(entries,magic,flag));manifest["appendedBytes"]=len(append)
    (a.output/"manifest.json").write_text(json.dumps(manifest,indent=2),encoding="utf-8")
    print(json.dumps(manifest))


if __name__=="__main__":main()
