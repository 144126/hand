# the checkout page the bars press, drawn at the same proportions as the 3D button
from PIL import Image,ImageDraw,ImageFont
F=lambda w,s: ImageFont.truetype(f'assets/InterTight-{w}.ttf',s)
W,H=1080,2400; U=W/2.86*.2478   # one 3D unit in pixels
def page(paid):
    im=Image.new('RGB',(W,H),(4,4,5)); d=ImageDraw.Draw(im); cx,cy=W/2,H/2
    w,h,c=9*U,4*U,.9*U; P=[(cx-w/2,cy-h/2),(cx+w/2-c,cy-h/2),(cx+w/2,cy-h/2+c),(cx+w/2,cy+h/2),(cx-w/2+c,cy+h/2),(cx-w/2,cy+h/2-c)]
    d.polygon(P,fill=(246,246,244) if not paid else (4,4,5),outline=(246,246,244),width=6)
    s=int(2.7*U*.7439); t='paid' if paid else 'pay $20'; f=F(800,s); d.text((cx,cy+.35*U),t,font=f,anchor='ms',fill=(8,8,9) if not paid else (246,246,244))
    d.text((90,170),'9:41',font=F(600,46),fill=(230,230,230),anchor='ls'); d.text((90,430),'checkout',font=F(800,120),fill=(246,246,244),anchor='ls')
    d.text((90,560),'1 pair of socks',font=F(600,58),fill=(150,150,152),anchor='ls'); d.text((W-90,560),'$20',font=F(600,58),fill=(150,150,152),anchor='rs')
    d.line((90,610,W-90,610),fill=(70,70,72),width=3)
    return im
page(0).save('assets/s_pay.png'); page(1).save('assets/s_paid.png')
