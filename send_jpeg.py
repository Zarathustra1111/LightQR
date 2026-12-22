#!/usr/bin/env python3
"""光传 · Mac JPEG 发送端。Python 3.9+，使用系统 Core Image 与 Tk。"""
import ctypes as C
from concurrent.futures import ThreadPoolExecutor
import functools
import hashlib
import math
from pathlib import Path
import os
import platform
import struct
import sys
import time
import zlib

LIMIT = 32 * 1024 * 1024
K, EXTRA = 24, 6
MODES = {"稳健": 320, "标准": 600, "高速": 960}


COLOR15 = "四色 15"
OCTO = "八色 8"
COLOR = "四色 8"
# Two levels of Y, Cb and Cr. Each camera plane carries an independent QR symbol.
PALETTE8 = ((9,126,9), (147,56,9), (9,100,147), (147,30,147),
            (109,226,109), (247,156,109), (109,200,247), (247,130,247))
# Index bit 1 = luminance (dark/light), bit 0 = Cb-Cr (warm/cool).
# Four colours even in the quiet zones; no extra colour for borders.
PALETTE = ((177, 31, 12), (0, 76, 182), (255, 218, 68), (82, 239, 255))
RGB_TABLES = {
    layers: tuple(bytes(p[k] for p in palette).ljust(256, b'\0') for k in range(3))
    for layers, palette in [(2, PALETTE), (3, PALETTE8)]
}
GRIDS = {COLOR15: (5, 3, 2), OCTO: (4, 2, 3), COLOR: (4, 2, 2), "8 码": (4, 2), "12 码": (4, 3), "15 码": (5, 3), "单码": (1, 1)}


class Layout:
    """Spread each display refresh over several recovery groups."""
    def __init__(self, tx, grid):
        self.tx, self.grid = tx, grid[:2]
        self.layers = grid[2] if len(grid)==3 else 1
        self.lanes = lanes = math.prod(grid)
        self.pages = math.ceil(tx.total / lanes)
        # Transpose runs of up to 'lanes' groups. A missed refresh normally
        # removes only one symbol from any given recovery group.
        self.order = []
        for base in range(0, tx.groups, lanes):
            for row in range(K + EXTRA):
                for g in range(base, min(base+lanes, tx.groups)):
                    i = g*(K + EXTRA)+row
                    if i < tx.total:
                        self.order.append(i)

    def indices(self, page, cycle):
        start = page*self.lanes
        # Coprime offsets alternate recovery rows between light and color,
        # and move missed packets to other tiles on the next loop.
        if self.lanes == 30:
            shift = (13*page + 17*cycle) % 30
        else:
            shift = (page + {1:3, 2:9, 3:7}[self.layers]*cycle) % self.lanes
        return [self.order[(start + (i+shift) % self.lanes) % self.tx.total]
                for i in range(self.lanes)]

    def page_for(self, group):
        return (group // self.lanes)*(K+EXTRA)

    def board(self, page, cycle, encoder):
        cols, rows = self.grid
        codes = [encoder.encode(self.tx.packet(i, cycle)) for i in self.indices(page, cycle)]
        pitch = max({320:79, 600:99, 960:119}[self.tx.block], max(n for n,_ in codes))+4
        width, height = pitch*cols, pitch*rows
        size = width*height
        out = bytearray(b'\xff') * (size*self.layers)
        for i,(n,raw) in enumerate(codes):
            inset=(pitch-n)//2
            pos=(i//cols*pitch+inset)*width+i%cols*pitch+inset
            for j in range(n):
                out[pos:pos+n]=raw[j*n:j*n+n]
                pos+=width
        if self.layers>1:
            # Combine whole planes with byte-aligned masks; never interpolate modules.
            bits = 0
            for i in range(self.layers):
                mask = 1 << (self.layers-1-i)
                plane = out[i*size:(i+1)*size].translate(bytes(128)+bytes([mask])*128)
                bits |= int.from_bytes(plane, 'little')
            index = bits.to_bytes(size, 'little')
            out = bytearray(3*size)
            for k,table in enumerate(RGB_TABLES[self.layers]):
                out[k::3] = index.translate(table)
        return width, height, bytes(out)


def multiply(a, b):
    result = 0
    while b:
        if b & 1:
            result ^= a
        b >>= 1
        a <<= 1
        if a >= 256:
            a ^= 0x11D
    return result


@functools.lru_cache(None)
def coefficients(p, i):
    # GF(256) Cauchy matrix. Data and parity use disjoint coordinates.
    inv = next(n for n in range(1, 256) if multiply(n, (p + K) ^ i) == 1)
    return bytes(multiply(n, inv) for n in range(256))


class Transfer:
    def __init__(self, data, block):
        if not data.startswith(b'\xff\xd8\xff') or b'\xff\xd9' not in data:
            raise ValueError("请选择完整的 JPEG / JPG 文件")
        if len(data) > LIMIT:
            raise ValueError("单张图片上限为 32 MiB")
        self.data, self.block = data, block
        digest = hashlib.sha256(data).digest()
        self.tag = digest.hex()[:8].upper()
        self.prefix = struct.pack(">4s32sIH", b'LQ01', digest, len(data), block)
        self.count = math.ceil(len(data) / block)
        self.groups = math.ceil(self.count / K)
        self.total = self.count + EXTRA * self.groups

    def packet(self, index, cycle=0):
        g, row = divmod(index, K + EXTRA)
        n = min(K, self.count - g * K)
        base = g * K * self.block

        def piece(i):
            offset = base + i * self.block
            return self.data[offset:offset+self.block].ljust(self.block, b'\x00')

        if row < n:
            body = piece(row)
        else:
            # Rotate recovery rows so a hard-to-scan symbol cannot stall later passes.
            row = n + (row - n + cycle * EXTRA) % (256 - K)
            value = 0
            for i in range(n):
                value ^= int.from_bytes(piece(i).translate(coefficients(row - n, i)), 'big')
            body = value.to_bytes(self.block, 'big')
        packet = self.prefix + struct.pack(">HB", g, row) + body
        return packet + struct.pack(">I", zlib.crc32(packet))


Ptr, U = C.c_void_p, C.c_ulong


class Rect(C.Structure):
    _fields_ = [(x, C.c_double) for x in ('x', 'y', 'w', 'h')]


class Encoder:
    """Use macOS Core Image directly, without a pip or network dependency."""
    def __init__(self):
        self.obj = C.CDLL('/usr/lib/libobjc.A.dylib')
        self.ci = C.CDLL('/System/Library/Frameworks/CoreImage.framework/CoreImage')
        self.fmt = C.c_int.in_dll(self.ci, 'kCIFormatL8').value
        self.cls = self.obj.objc_getClass
        self.sel = self.obj.sel_registerName
        for fn in [self.cls, self.sel]:
            fn.restype, fn.argtypes = Ptr, [C.c_char_p]
        num = self.call(self.cls(b'NSNumber'), b'numberWithBool:', (C.c_bool,), True)
        opts = self.call(self.cls(b'NSDictionary'), b'dictionaryWithObject:forKey:', (Ptr, Ptr), num, Ptr.in_dll(self.ci,'kCIContextUseSoftwareRenderer'))
        self.ctx = self.call(self.cls(b'CIContext'), b'contextWithOptions:', (Ptr,), opts)
        if not self.ctx:
            raise RuntimeError("无法创建 Core Image 上下文")
        self.call(self.ctx, b'retain')

    def call(self, target, name, types=(), *args, ret=Ptr):
        fn = C.CFUNCTYPE(ret, Ptr, Ptr, *types)(('objc_msgSend', self.obj))
        return fn(target, self.sel(name), *args)

    def string(self, value):
        return self.call(self.cls(b'NSString'), b'stringWithUTF8String:', (C.c_char_p,), value)

    def encode(self, packet):
        pool = self.call(self.cls(b'NSAutoreleasePool'), b'new')
        try:
            f = self.call(self.cls(b'CIFilter'), b'filterWithName:', (Ptr,),
                          self.string(b'CIQRCodeGenerator'))
            raw = self.call(self.cls(b'NSData'), b'dataWithBytes:length:',
                            (C.c_char_p, U), packet, len(packet))
            for key, value in [(b'inputMessage', raw), (b'inputCorrectionLevel', self.string(b'L'))]:
                self.call(f, b'setValue:forKey:', (Ptr, Ptr), value, self.string(key), ret=None)
            img = self.call(f, b'outputImage')
            if not img:
                raise RuntimeError("二维码生成失败")
            if platform.machine() == "x86_64":
                rect = Rect()
                stret = C.CFUNCTYPE(None, C.POINTER(Rect), Ptr, Ptr)(('objc_msgSend_stret', self.obj))
                stret(C.byref(rect), img, self.sel(b'extent'))
            else:
                rect = self.call(img, b'extent', ret=Rect)
            w = int(rect.w)
            if not 21 <= w <= 200:
                raise RuntimeError("无效的二维码尺寸")
            buf = C.create_string_buffer(w*w)
            self.call(self.ctx, b'render:toBitmap:rowBytes:bounds:format:colorSpace:',
                      (Ptr, Ptr, U, Rect, C.c_int, Ptr), img, buf, w, rect, self.fmt, None, ret=None)
            border = b'\xff'*4
            padding = b'\xff' * (4*(w+8))
            raw = buf.raw
            pixels = padding + b''.join(border + raw[i:i+w] + border for i in range(0, w*w, w)) + padding
            return w+8, pixels
        finally:
            self.call(pool, b'drain', ret=None)


class Sender:
    BG, PANEL, INK, SOFT, GREEN = '#0E1C20', '#172C31', '#F3FAFA', '#ADC4C6', '#72EDD0'

    def __init__(self, root, paths=()):
        import tkinter as tk
        from tkinter import ttk
        self.root = root
        self.enc = Encoder()
        self.pool = ThreadPoolExecutor(max_workers=3)
        self.pending = {}
        self.layout = self.frame = None
        self.last_key = None
        self.last_tick = self.hz = 0.
        self.paths, self.at = [], 0
        self.tx, self.job = None, None
        self.index, self.round = 0, 1
        self.running = self.full = False
        self.mode = tk.StringVar(value='标准')
        self.rate = tk.StringVar(value='6')
        self.grid = tk.StringVar(value=COLOR15)
        self.group = tk.StringVar(value='1')
        root.title('光传 5.0  ·  JPEG 发送')
        root.configure(bg=self.BG)
        root.minsize(960, 560)
        root.geometry(f"{min(1380, root.winfo_screenwidth()-40)}x{min(860, root.winfo_screenheight()-110)}")
        self.panel = panel = tk.Frame(root, bg=self.PANEL, width=300)
        panel.pack(side='right', fill='y')
        panel.pack_propagate(False)
        body = tk.Frame(panel, bg=self.PANEL)
        body.pack(fill='both', expand=True, padx=23, pady=20)
        self.screen = tk.Canvas(root, bg=self.BG, highlightthickness=0)
        self.screen.pack(side='left', fill='both', expand=True, padx=14, pady=14)

        def label(parent, text, size=14, color=None, bold=False, pad=0):
            lab = tk.Label(parent, text=text, bg=self.PANEL, fg=color or self.INK,
                           font=('PingFang SC', size, 'bold' if bold else 'normal'),
                           justify='left', anchor='w', bd=0)
            lab.pack(fill='x', pady=pad)
            return lab

        def row(pad=0):
            f = tk.Frame(body, bg=self.PANEL)
            f.pack(fill='x', pady=pad)
            return f

        def button(parent, text, fn, main=False, side='top'):
            bg = self.GREEN if main else '#29444A'
            widget = tk.Label(parent, text=text, bg=bg, fg=self.BG if main else self.INK,
                              font=('PingFang SC', 14, 'bold'), cursor='pointinghand',
                              padx=8, pady=8, takefocus=True)
            widget.pack(fill='x', expand=True, side=side)
            widget.bind('<Button-1>', lambda e: fn())
            widget.bind('<Return>', lambda e: fn())
            widget.bind('<Enter>', lambda e: widget.configure(bg='#98F7E1' if main else '#34555D'))
            widget.bind('<Leave>', lambda e: widget.configure(bg=bg))
            return widget

        label(body, '光传 5.0   /   JPEG 发送', 20, self.GREEN, True)
        self.name = label(body, '还未选择照片', 15, bold=True, pad=(16, 2))
        self.meta = label(body, '支持 JPG、JPEG 多选', 12, self.SOFT, pad=(0, 9))
        top = row()
        button(top, '选择照片', self.choose, side='left')
        button(top, '上一张', lambda: self.move(-1), side='left')
        button(top, '下一张', lambda: self.move(1), side='left')
        label(body, '同屏模式          密度         屏 / 秒', 13, self.SOFT, pad=(17, 3))
        settings = row()
        grid = ttk.Combobox(settings, values=list(GRIDS), textvariable=self.grid, width=9, state='readonly')
        grid.pack(side='left')
        grid.bind('<<ComboboxSelected>>', self.change_grid)
        mode = ttk.Combobox(settings, values=list(MODES), textvariable=self.mode, width=5, state='readonly')
        mode.pack(side='left', padx=4)
        mode.bind('<<ComboboxSelected>>', self.change_mode)
        ttk.Combobox(settings, values=['2','4','6','8','10','12','15','20','24','30'],
                     textvariable=self.rate, width=4, state='readonly').pack(side='right')
        self.line = label(body, '等待播放', 16, bold=True, pad=(18, 2))
        self.progress = tk.Canvas(body, height=5, bg='#325057', highlightthickness=0)
        self.progress.pack(fill='x', pady=4)
        self.stats = label(body, '选择照片后自动循环播放', 12, self.SOFT, pad=(0, 9))
        self.play = button(body, '选择照片并播放', self.toggle, True)
        jump = row((12, 0))
        entry = ttk.Entry(jump, textvariable=self.group, width=6, justify='center')
        entry.pack(side='left', padx=(0, 6))
        entry.bind('<Return>', lambda e: self.jump())
        button(jump, '跳到组', self.jump, side='left')
        button(jump, '全屏', self.fullscreen, side='left')
        label(body, '手机横屏，整片码区对准取景框。\n手机提示保存后再切换下一张。\n空格 暂停 / 继续     F 全屏     Esc 返回', 12, self.SOFT, pad=(16, 0))
        root.bind('<space>', self.space)
        root.bind('<f>', lambda e: self.fullscreen())
        root.bind('<Escape>', lambda e: self.fullscreen() if self.full else None)
        self.screen.bind('<Configure>', lambda e: self.render())
        self.screen.bind('<Button-1>', lambda e: self.toggle())
        if paths:
            self.load(list(map(Path, paths)), 0)

    def choose(self):
        from tkinter import filedialog
        was = self.running
        self.pause()
        names = filedialog.askopenfilenames(title='选择要传输的 JPEG 图片',
                    filetypes=[('JPEG 图片', '*.jpg *.jpeg *.JPG *.JPEG'), ('所有文件', '*')])
        if names:
            self.load(list(map(Path, names)), 0)
        elif was:
            self.resume()

    def move(self, delta):
        if not self.paths:
            return self.choose()
        if len(self.paths) > 1:
            self.load(self.paths, (self.at+delta) % len(self.paths))

    def load(self, paths, at):
        from tkinter import messagebox
        path = paths[at]
        try:
            if path.stat().st_size > LIMIT:
                raise ValueError('单张图片上限为 32 MiB')
            tx = Transfer(path.read_bytes(), MODES[self.mode.get()])
        except (ValueError, OSError) as exc:
            messagebox.showerror('无法发送', str(exc))
            return
        self.paths, self.at, self.tx = paths, at, tx
        name = path.name
        if len(name) > 19:
            name = name[:10]+'…'+name[-7:]
        self.name.configure(text=f'{at+1}/{len(paths)}   {name}')
        self.meta.configure(text=f'{tx.tag}   ·   {len(tx.data)/1024:,.1f} KiB   ·   原图')
        self.restart()

    def change_mode(self, event):
        if self.tx and self.tx.block != MODES[self.mode.get()]:
            from tkinter import messagebox
            if not messagebox.askokcancel('切换密度', '更改密度后，手机需点「重新扫描」。继续吗？'):
                self.mode.set(next(k for k,v in MODES.items() if v == self.tx.block))
                return
            self.tx = Transfer(self.tx.data, MODES[self.mode.get()])
            self.restart()

    def change_grid(self, event):
        if not self.tx:
            return
        index = self.layout.order[self.index*self.layout.lanes]
        self.restart(index//(K+EXTRA))

    def restart(self, group=0):
        self.pause()
        for future in self.pending.values():
            future.cancel()
        self.pending.clear()
        self.last_key = self.frame = None
        self.screen.delete('all')
        self.layout = Layout(self.tx, GRIDS[self.grid.get()])
        self.group.set(str(group+1))
        self.index, self.round = self.layout.page_for(group), 1
        self.resume()

    def jump(self):
        if not self.tx:
            return
        from tkinter import messagebox
        try:
            g = int(self.group.get())
            if not 1 <= g <= self.tx.groups:
                raise ValueError()
        except ValueError:
            messagebox.showinfo('跳到组', f'请输入 1 到 {self.tx.groups} 之间的组号')
            return
        self.pause()
        self.index = self.layout.page_for(g-1)
        self.round += 1
        self.resume()

    def space(self, event):
        if event.widget.winfo_class() != 'TEntry':
            self.toggle()
            return 'break'

    def fullscreen(self):
        self.full = not self.full
        if self.full:
            self.panel.pack_forget()
        else:
            self.panel.pack(side='right', fill='y', before=self.screen)
        self.root.attributes('-fullscreen', self.full)

    def toggle(self):
        if not self.tx:
            self.choose()
        elif self.running:
            self.pause()
        else:
            self.resume()

    def pause(self):
        self.running = False
        if self.job is not None:
            self.root.after_cancel(self.job)
            self.job = None
        self.play.configure(text='继续播放' if self.tx else '选择照片并播放')

    def resume(self):
        self.running = True
        self.last_tick = self.hz = 0.
        self.play.configure(text='暂停播放')
        self.tick()

    def tick(self):
        start = time.monotonic()
        board = self.layout
        keys = [divmod((self.round-1)*board.pages+self.index+i, board.pages) for i in range(5)]
        for key in list(self.pending):
            if key not in keys:
                self.pending.pop(key).cancel()
        for cycle, page in keys:
            if (cycle, page) not in self.pending:
                self.pending[cycle, page] = self.pool.submit(board.board, page, cycle, self.enc)
        future = self.pending[keys[0]]
        if not future.done():
            self.job = self.root.after(3, self.tick)
            return
        try:
            self.frame = future.result()
        except Exception as exc:
            from tkinter import messagebox
            self.pause()
            messagebox.showerror('生成失败',str(exc))
            return
        if self.last_tick:
            hz = 1 / max(.001, start-self.last_tick)
            self.hz = .8*self.hz+.2*hz if self.hz else hz
        self.last_tick = start
        self.last_key = keys[0]
        self.render()
        delay = 1/int(self.rate.get()) - (time.monotonic()-start)
        self.job = self.root.after(max(2, round(delay*1000)), self.advance)

    def advance(self):
        self.job = None
        if not self.running:
            return
        self.index = (self.index+1) % self.layout.pages
        if self.index == 0:
            self.round += 1
        self.tick()

    def render(self):
        import tkinter as tk
        c, tx = self.screen, self.tx
        w, h = c.winfo_width(), c.winfo_height()
        if min(w,h) < 100:
            return
        c.delete('all')
        x, y = w//2, h//2
        if not tx:
            for dx, dy in [(-52,-52),(8,-52),(-52,8),(8,8)]:
                c.create_rectangle(x+dx,y+dy-32,x+dx+44,y+dy+12,outline=self.GREEN,width=5)
                c.create_rectangle(x+dx+13,y+dy-19,x+dx+31,y+dy-1,fill=self.GREEN,width=0)
            c.create_text(x,y+76,text='点此选择 JPEG 照片',fill=self.INK,font=('PingFang SC',21,'bold'))
            c.create_text(x,y+112,text='离线传输   ·   原图无损   ·   自动补帧',fill=self.SOFT,font=('PingFang SC',14))
            return
        if self.frame is None:
            return
        width, height, pixels = self.frame
        scale = max(1, min(w//width,h//height))
        fmt = 'P6' if len(pixels)==width*height*3 else 'P5'
        img = tk.PhotoImage(data=f'{fmt}\n{width} {height}\n255\n'.encode()+pixels,format='PPM')
        self.photo = img.zoom(scale,scale) if scale>1 else img
        c.create_image(x,y,image=self.photo)
        cycle, page = self.last_key
        groups = [i//(K+EXTRA)+1 for i in self.layout.indices(page,cycle)]
        span = str(min(groups)) if min(groups)==max(groups) else f'{min(groups)}–{max(groups)}'
        self.line.configure(text=f'第 {cycle+1} 轮   ·   {span} / {tx.groups} 组')
        self.progress.delete('all')
        self.progress.create_rectangle(0,0,self.progress.winfo_width()*(page+1)/self.layout.pages,5,
                                       fill=self.GREEN,width=0)
        sec = math.ceil(self.layout.pages/int(self.rate.get()))
        self.stats.configure(text=f'{page+1}/{self.layout.pages} 屏  ·  {self.hz:.1f} 屏/秒  ·  目标 {sec} 秒/轮')


def main():
    if sys.platform != 'darwin':
        raise SystemExit('发送端需要 macOS')
    try:
        import tkinter as tk
    except ImportError:
        raise SystemExit('缺少 Tk，请安装 python.org 的 macOS 版 Python 3。')
    import subprocess
    root = tk.Tk()
    app = Sender(root, sys.argv[1:])
    awake = subprocess.Popen(['/usr/bin/caffeinate','-d','-w',str(os.getpid())])
    try:
        root.mainloop()
    finally:
        awake.terminate()
        app.pool.shutdown(wait=True, cancel_futures=True)


if __name__ == '__main__':
    main()
