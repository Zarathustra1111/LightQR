from send_jpeg import *
e=Encoder()
for m in MODES.values():
 d=Transfer(Path('work/photo.jpg').read_bytes(),m)
 with open('work/%d.bin'%m,'wb') as fp:
  for i in range(d.total):
   b=d.packet(i)
   w,p=e.encode(b)
   fp.write(struct.pack('>I',w)+p+struct.pack('>I',len(b))+b)
