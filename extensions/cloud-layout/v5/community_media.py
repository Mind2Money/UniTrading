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
        (slot='discard' OR ((slot IS NULL OR slot='uploading') AND created<?)) LIMIT 1000""",(now-86400,)).fetchall()
    for ident, in rows:
        # Reserve stale uploads before external I/O so they cannot be attached mid-cleanup.
        n=db.execute("""UPDATE social_media SET slot='discard' WHERE id=? AND post IS NULL
                        AND (slot IN ('discard','uploading') OR slot IS NULL)""",(ident,)).rowcount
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
    # Decode, remove metadata and persist outside any SQLite transaction.
    try:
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
    db.execute("UPDATE social_media SET slot=NULL WHERE id=?",(ident,))
    return reply(ident)
