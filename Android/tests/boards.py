from send_jpeg import *
e=Encoder()
for size in (600,960,320):
 tx=Transfer(Path('work/photo.jpg').read_bytes(),size)
 for code,grid in GRIDS.items():
  l=Layout(tx,grid)
  with open('work/g%d_%d.bin'%(l.lanes,size),'wb') as fp:
   for page in range(l.pages):
    w,h,b=l.board(page,0,e)
    fp.write(struct.pack('>II',w,h)+b)
  print(code,size,l.pages)
