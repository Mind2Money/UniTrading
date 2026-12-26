"""Authenticated, immutable JPEG variants. No arbitrary keys, paths, URLs or raw image downloads."""
from io import BytesIO
import json
import os
from pathlib import Path
import re
import secrets
import time

import community_extra as social


def variants(raw):
    from PIL import Image, ImageOps
    with Image.open(BytesIO(raw),formats=['PNG','JPEG','WEBP']) as src:
        if src.width*src.height>16000000 or getattr(src,'is_animated',False):
            raise ValueError('size')
        src.thumbnail((2048,2048))
        image=ImageOps.exif_transpose(src).convert('RGB')
        image.info.clear()
        for size,width,quality in [('full',2048,88),('thumb',640,76)]:
            image.thumbnail((width,width),getattr(Image,'Resampling',Image).LANCZOS)
            out=BytesIO()
            image.save(out,format='JPEG',quality=quality,optimize=True)
            if out.tell() > (4*1024*1024 if size=='full' else 400*1024): raise ValueError('size')
            yield size,out.getvalue()


def report_parts(raw,now):
    """Validate a client-rendered pair. This is a format check, never broker verification."""
    import community_studio as studio
    from service import social_day
    from PIL import Image
    cut=raw.find(b'\n',5,2054)
    if cut<0: raise ValueError('header')
    info=json.loads(raw[5:cut].decode('utf-8'))
    if (type(info) is not dict or set(info)!={'version','source','board','kind','day','count','card','bytes'}
            or type(info['version']) is not int or info['version']!=1
            or info['source'] not in ('Tradovate','Rithmic') or info['board'] not in ('live','eval')
            or type(info['count']) is not int or type(info['bytes']) is not int):
        raise ValueError('header')
    card=info['card']
    if (not studio.valid_card(card,now) or set(card)!={'kind','symbol','at','start','side','seconds'}
            or card['kind']!='review' or card['at']>now+180 or info['day']!=social_day(card['at'])):
        raise ValueError('card')
    kind,count=info['kind'],info['count']
    if kind=='DAY':
        valid=card['symbol']=='DAY' and card['seconds']==86400 and card['side']=='每日战报' and 1<=count<=100000
    else:
        valid=(card['symbol']!='DAY' and card['seconds'] in (60,300,900) and (
            kind=='SINGLE' and count==1 and card['side'] in ('多单','空单') or
            kind=='MULTI' and 2<=count<=12 and card['side']=='多笔复盘'))
    if not valid: raise ValueError('kind')
    split=cut+1+info['bytes']
    if not (0<info['bytes']<=2097152 and 0<len(raw)-split<=409600):
        raise ValueError('size')
    parts=[('full',raw[cut+1:split]),('thumb',raw[split:])]
    for (_,data),shape in zip(parts,[(1692,900),(752,400)]):
        # Only baseline, single-scan JFIF from the renderer. No EXIF, comments, trailers or extra frames.
        if (not data.startswith(b'\xff\xd8\xff\xe0\x00\x10JFIF\x00') or not data.endswith(b'\xff\xd9')
                or re.search(b'\xff[\xe1-\xef\xfe\xc2]',data) or data.count(b'\xff\xda')!=1
                or data.count(b'\xff\xd9')!=1 or data.count(b'\xff\xd8')!=1):
            raise ValueError('jpeg')
        with Image.open(BytesIO(data),formats=['JPEG']) as image:
            if (image.size!=shape or image.mode!='RGB' or len(image.applist)!=1
                    or image.applist[0][0]!='APP0' or image.applist[0][1][-2:]!=b'\0\0'):
                raise ValueError('shape')
            image.load()  # bounded decode only, no raster creation from trading data, resize or encoding
    return info,parts


class Media:
    def __init__(self,db_path):
        self.bucket=os.getenv('UT_MEDIA_BUCKET')
        if not self.bucket:
            self.root=Path(os.environ.get('UT_MEDIA_DIR',db_path+'.media'))
            self.root.mkdir(mode=0o700,parents=True,exist_ok=True)
            return
        import boto3
        from botocore.config import Config
        endpoint=os.getenv('UT_MEDIA_ENDPOINT')
        if endpoint and not endpoint.startswith('https://'): raise ValueError('endpoint')
        self.client=boto3.client('s3',endpoint_url=endpoint,region_name=os.getenv('UT_MEDIA_REGION'),
            config=Config(signature_version='s3v4',connect_timeout=4,read_timeout=10,
                          retries={'max_attempts':2},s3={'addressing_style':'virtual'}))

    def write(self,key,data):
        if self.bucket:
            self.client.put_object(Bucket=self.bucket,Key='community/'+key,Body=data,ContentType='image/jpeg',
                                   CacheControl='private,max-age=60')
        else:
            with (self.root/key).open('xb') as f: f.write(data)

    def read(self,key):
        if not self.bucket: return (self.root/key).read_bytes()
        # Use a separate, short-lived capability. Never forward the community token to the CDN.
        path='community/'+key
        cdn=os.getenv('UT_MEDIA_CDN')
        if cdn:
            from botocore.signers import CloudFrontSigner
            from datetime import datetime, timezone
            from cryptography.hazmat.primitives import hashes, serialization
            from cryptography.hazmat.primitives.asymmetric import padding
            signer=serialization.load_pem_private_key(Path(os.environ['UT_CDN_PRIVATE_KEY']).read_bytes(),password=None)
            auth=CloudFrontSigner(os.environ['UT_CDN_KEY_ID'],lambda b: signer.sign(b,padding.PKCS1v15(),hashes.SHA1()))
            url=auth.generate_presigned_url(cdn.rstrip('/')+'/'+path,
                date_less_than=datetime.fromtimestamp(time.time()+60,timezone.utc))
        else:
            url=self.client.generate_presigned_url('get_object',Params={'Bucket':self.bucket,'Key':path},ExpiresIn=60)
        if not url.startswith('https://'): raise ValueError('endpoint')
        return url.encode('ascii')

    def discard(self,ident):
        if not re.fullmatch('[a-f0-9]{32}',ident):raise ValueError('unknown media')
        for size in ('thumb','full'):
            key=ident+'-'+size+'.jpg'
            if self.bucket:self.client.delete_object(Bucket=self.bucket,Key='community/'+key)
            else:(self.root/key).unlink(missing_ok=True)


def cleanup(db,path,now):
    store=Media(path)
    rows=db.execute("""SELECT id FROM social_media WHERE post IS NULL AND
        (slot='discard' OR ((slot IS NULL OR slot IN ('uploading','trade')) AND created<?)) LIMIT 1000""",(now-86400,)).fetchall()
    for ident, in rows:
        # Reserve stale uploads before external I/O so they cannot be attached mid-cleanup.
        n=db.execute("""UPDATE social_media SET slot='discard' WHERE id=? AND post IS NULL
                        AND (slot IN ('discard','uploading','trade') OR slot IS NULL)""",(ident,)).rowcount
        db.commit()
        if n:
            store.discard(ident)
            db.execute("DELETE FROM social_media WHERE id=? AND slot='discard'",(ident,))
            db.commit()


def send(db,raw,who,now,db_path,reply):
    social.bind(db,who)
    if not db.execute(social.ENABLED+' AND name=?',(who,)).fetchone():return reply('DENIED',403)
    if raw.startswith(b'{'):
        try:
            data=json.loads(raw)
            ident,size=data['id'],data['size']
            if not isinstance(ident,str) or not re.fullmatch('[a-f0-9]{32}',ident) or size not in ('full','thumb'):
                return reply('FORMAT',400)
        except (ValueError,TypeError,KeyError,RecursionError):return reply('FORMAT',400)
        row=db.execute("""SELECT owner,post,slot FROM social_media WHERE id=? AND EXISTS ("""+social.ENABLED+" AND name=social_media.owner)",
                       (ident,)).fetchone()
        if not row:return reply('UNKNOWN',404)
        owner,post,slot=row
        if post is not None:
            if not db.execute("SELECT 1 FROM social_notes WHERE id=? AND "+social.NOTE_VISIBLE,(post,)).fetchone():
                return reply('UNKNOWN',404)
        elif slot in ('reply','indicator'):
            from service import social_day
            if slot=='reply':
                ref=db.execute("SELECT c.item FROM reply_info r JOIN social_comments c ON c.id=r.id WHERE r.photo=?",(ident,)).fetchone()
            else:
                ref=db.execute("SELECT 's'||script FROM indicator_info WHERE cover=?",(ident,)).fetchone()
            if not ref or not social.owner_of(db,ref[0],social_day(now)):
                return reply('UNKNOWN',404)
        elif slot not in ('avatar','cover') and (owner!=who or slot is not None):
            return reply('UNKNOWN',404)
        db.commit()
        try:return reply(Media(db_path).read(ident+'-'+size+'.jpg'))
        except Exception:return reply('UNAVAILABLE',503)
    if not raw:return reply('FORMAT',400)
    if db.execute("SELECT count(*) FROM social_media WHERE owner=? AND created>?",(who,now-86400)).fetchone()[0]>=40:
        return reply('QUOTA',429)
    ident=secrets.token_hex(16)
    db.execute('INSERT INTO social_media(id,owner,created,slot) VALUES(?,?,?,?)',(ident,who,now,'uploading'))
    db.commit()
    # Validate and persist outside any SQLite transaction. Only profile/cover uploads need transcoding.
    info=None
    try:
        if raw.startswith(b'UTR1\n'):
            info,parts=report_parts(raw,now)
        else:
            parts=list(variants(raw))
    except ImportError:
        return reply('UNAVAILABLE',503)
    except Exception:
        return reply('FORMAT',400)
    try:
        store=Media(db_path)
        for size,body in parts:
            store.write(ident+'-'+size+'.jpg',body)
    except Exception:
        return reply('UNAVAILABLE',503)
    if not db.execute("UPDATE social_media SET slot=? WHERE id=? AND slot='uploading'",
                      ('trade' if info else None,ident)).rowcount:
        return reply('UNAVAILABLE',503)
    if info:
        db.execute("INSERT INTO trade_images(id,meta) VALUES(?,?)",(ident,json.dumps(info)))
    return reply(ident)
