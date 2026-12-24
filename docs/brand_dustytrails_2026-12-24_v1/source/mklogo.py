from PIL import Image, ImageDraw, ImageFont, ImageFilter, ImageChops
F7='package/files/fredoka-latin-700-normal.woff'
NAVY=(10,26,62); WHITE=(255,255,255)
def grad(size, stops):
    w,h=size; g=Image.new('RGB',(1,h))
    for y in range(h):
        t=y/(h-1)
        for i in range(len(stops)-1):
            t0,c0=stops[i]; t1,c1=stops[i+1]
            if t0<=t<=t1:
                u=(t-t0)/(t1-t0); g.putpixel((0,y),tuple(int(c0[k]+(c1[k]-c0[k])*u) for k in range(3))); break
    return g.resize((w,h))
GOLD=[(0,(250,232,60)),(0.45,(240,175,20)),(1,(252,105,0))]
BLUE=[(0,(235,250,255)),(0.45,(150,225,255)),(1,(60,190,250))]
OGC=[(0,(255,214,80)),(1,(255,180,40))]
def word_layer(txt, size, stops, navy_w, white_w, skew=0):
    f=ImageFont.truetype(F7,size); b=f.getbbox(txt); pad=navy_w+white_w+12
    W=b[2]-b[0]+2*pad; H=b[3]-b[1]+2*pad
    m=Image.new('L',(W,H),0); ImageDraw.Draw(m).text((pad-b[0],pad-b[1]),txt,font=f,fill=255)
    def grow(mask,r): return mask.filter(ImageFilter.MaxFilter(2*r+1)) if r>0 else mask
    navy=grow(m,navy_w//2*2//2) ; navy=m.filter(ImageFilter.GaussianBlur(0)); 
    white=dil(m,navy_w+white_w); navy=ero(dil(m,navy_w+white_w+4),white_w+4) if white_w else ero(dil(m,navy_w+6),6)
    out=Image.new('RGBA',(W,H),(0,0,0,0))
    sh=white.filter(ImageFilter.GaussianBlur(4)); shl=Image.new('RGBA',(W,H),(0,0,0,0)); shl.putalpha(sh.point(lambda v:int(v*0.55)))
    out.alpha_composite(shl,(4,6))
    wl=Image.new('RGBA',(W,H),WHITE+(255,)); wl.putalpha(white); out.alpha_composite(wl)
    nl=Image.new('RGBA',(W,H),NAVY+(255,)); nl.putalpha(navy); out.alpha_composite(nl)
    gl=grad((W,H),[(0,stops[0][1]),((pad+ (b[3]-b[1])*stops[1][0])/H,stops[1][1]),((H-pad)/H,stops[-1][1]),(1,stops[-1][1])]).convert('RGBA'); gl.putalpha(m); out.alpha_composite(gl)
    if skew: out=out.transform(out.size,Image.AFFINE,(1,skew,-skew*H/2,0,1,0),Image.BICUBIC)
    return out
def ero(m,r):
    out=m
    while r>0:
        k=min(r,3); out=out.filter(ImageFilter.MinFilter(2*k+1)); r-=k
    return out.filter(ImageFilter.GaussianBlur(1))
def dil(m,r):
    # round dilation by distance: repeat small max filters
    out=m
    while r>0:
        k=min(r,3); out=out.filter(ImageFilter.MaxFilter(2*k+1)); r-=k
    return out.filter(ImageFilter.GaussianBlur(1))
def logo(scale=1.0, tm=True, offgrid=True):
    s=lambda v:int(v*scale)
    a=word_layer('Dusty',s(150),GOLD,s(14),s(7),skew=0.08)
    b=word_layer('Trails',s(150),BLUE,s(14),s(7),skew=0.08)
    og=word_layer('OG',s(64),OGC,s(8),0)
    gap=-s(18)
    W=a.width+b.width+gap+og.width; H=a.height+(s(80) if offgrid else 0)+s(10)
    c=Image.new('RGBA',(W,H),(0,0,0,0))
    c.alpha_composite(a,(0,s(30))); c.alpha_composite(b,(a.width+gap,s(30)))
    ox=a.width+gap+b.width-s(40); c.alpha_composite(og,(ox,0))
    if tm:
        f=ImageFont.truetype(F7,s(30)); d=ImageDraw.Draw(c); d.text((ox+og.width-s(12),s(8)),'\u2122',font=f,fill=(255,200,58),stroke_width=s(3),stroke_fill=NAVY)
    if offgrid:
        o=word_layer('OFF GRID',s(64),OGC,s(8),0)
        c.alpha_composite(o,(int((a.width+gap+b.width)/2-o.width/2+s(30)),a.height+s(30)-s(42)))
    bb=c.getbbox(); return c.crop(bb)
if __name__=='__main__':
    L=logo(); L.save('dt_logo_full.png')
    bg=Image.new('RGBA',(L.width+80,L.height+80),(20,60,150,255)); bg.alpha_composite(L,(40,40)); bg.convert('RGB').save('dt_logo_view.png')
    print(L.size)
