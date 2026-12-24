from PIL import Image, ImageDraw, ImageFont
from mklogo import word_layer, GOLD, BLUE, NAVY, F7
OG=Image.open('og_crop.png'); OFF=Image.open('offgrid_crop.png')
def wordmark(size, navy, white):
    a=word_layer('Dusty',size,GOLD,navy,white,skew=0.08); b=word_layer('Trails',size,BLUE,navy,white,skew=0.08)
    gap=-int(size*0.12); r=Image.new('RGBA',(a.width+b.width+gap,max(a.height,b.height)),(0,0,0,0))
    r.alpha_composite(a,(0,0)); r.alpha_composite(b,(a.width+gap,0)); return r.crop(r.getbbox())
def full_logo(tm=False, W=700):
    wm=wordmark(160,15,8); wmw=W-OG.width+30; wm=wm.resize((wmw,int(wm.height*wmw/wm.width)),Image.LANCZOS)
    H=30+wm.height+OFF.height-8
    c=Image.new('RGBA',(W+40,H+10),(0,0,0,0))
    c.alpha_composite(wm,(0,30)); c.alpha_composite(OG,(wmw-30,0))
    c.alpha_composite(OFF,((wmw-OFF.width)//2,30+wm.height-8))
    if tm:
        d=ImageDraw.Draw(c); d.text((wmw-30+OG.width+2,-2),'\u2122',font=ImageFont.truetype(F7,26),fill=(255,200,58),stroke_width=3,stroke_fill=NAVY)
    return c.crop(c.getbbox())
def icon(N):
    src=Image.open('/mnt/user-data/uploads/GroupTrack/inbox/og_brand_2026-11-07b/ios_appicon_1024_2026-12-02.png').convert('RGB').resize((N,N),Image.LANCZOS)
    d=ImageDraw.Draw(src); d.rectangle((0,int(N*0.17),N,int(N*0.39)),fill=(30,30,30))   # remove the old wordmark band, keep the OG exactly
    wm=wordmark(240,14,0); tw=int(N*0.80); wm=wm.resize((tw,int(wm.height*tw/wm.width)),Image.LANCZOS)
    im=src.convert('RGBA'); im.alpha_composite(wm,((N-tw)//2,int(N*0.28)-wm.height//2)); return im.convert('RGB')
if __name__=='__main__':
    L=full_logo(); L.save('DustyTrailsOG_logo_transparent.png')
    T=full_logo(tm=True); T.save('DustyTrailsOG_logo_transparent_tm.png')
    h=T.resize((int(T.width*96/T.height),96),Image.LANCZOS); h.save('dustytrails-og-logo-header-tm.png')
    h2=L.resize((int(L.width*96/L.height),96),Image.LANCZOS); h2.save('dustytrails-og-logo-header.png')
    for n in (1024,512): icon(n).save(f'DustyTrailsOG_icon_{n}.png')
    print(L.size,T.size,h.size,h2.size)
