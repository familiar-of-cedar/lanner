#!/usr/bin/env python3
"""A virtual Xbox 360 pad on /dev/uinput that presses d-pad right and left in turn and writes when.

    pad.py --out presses.txt --port N [--port M ...] [--count 40] [--gap 0.35] [--start 4]

Each press is one evdev report (ABS_HAT0X) and one datagram ("+right", "-right", ...) to each 127.0.0.1 port, sent
together; the line "<unix time us> <side>" is written just before them. Gaps get a random 0 to 33 ms so presses
do not lock to the frame."""
import argparse, fcntl, os, random, socket, struct, time

UI_SET_EVBIT, UI_SET_KEYBIT, UI_SET_ABSBIT = 0x40045564, 0x40045565, 0x40045567
UI_DEV_SETUP, UI_ABS_SETUP, UI_DEV_CREATE, UI_DEV_DESTROY = 0x405C5503, 0x401C5504, 0x5501, 0x5502
EV_SYN, EV_KEY, EV_ABS = 0, 1, 3
ABS_X, ABS_Y, ABS_Z, ABS_RX, ABS_RY, ABS_RZ, ABS_HAT0X, ABS_HAT0Y = 0, 1, 2, 3, 4, 5, 16, 17
BUTTONS = (0x130, 0x131, 0x133, 0x134, 0x136, 0x137, 0x13A, 0x13B, 0x13C, 0x13D, 0x13E)


def emit(fd, kind, code, value):
    os.write(fd, struct.pack("llHHi", 0, 0, kind, code, value))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--port", type=int, action="append", required=True)
    ap.add_argument("--count", type=int, default=40)
    ap.add_argument("--gap", type=float, default=0.35)
    ap.add_argument("--start", type=float, default=4.0)
    a = ap.parse_args()
    fd = os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)
    fcntl.ioctl(fd, UI_SET_EVBIT, EV_KEY)
    fcntl.ioctl(fd, UI_SET_EVBIT, EV_ABS)
    for b in BUTTONS:
        fcntl.ioctl(fd, UI_SET_KEYBIT, b)
    for axis, lo, hi in ((ABS_X, -32768, 32767), (ABS_Y, -32768, 32767), (ABS_RX, -32768, 32767), (ABS_RY, -32768, 32767),
                         (ABS_Z, 0, 255), (ABS_RZ, 0, 255), (ABS_HAT0X, -1, 1), (ABS_HAT0Y, -1, 1)):
        fcntl.ioctl(fd, UI_SET_ABSBIT, axis)
        fcntl.ioctl(fd, UI_ABS_SETUP, struct.pack("HHiiiiii", axis, 0, 0, lo, hi, 0, 0, 0))
    name = b"Microsoft X-Box 360 pad"
    fcntl.ioctl(fd, UI_DEV_SETUP, struct.pack("HHHH80sI", 3, 0x045E, 0x028E, 0x0114, name, 0))
    fcntl.ioctl(fd, UI_DEV_CREATE)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        time.sleep(a.start)
        with open(a.out, "w") as out:
            for i in range(a.count):
                side, value = ("right", 1) if i % 2 == 0 else ("left", -1)
                out.write("%d %s\n" % (time.time() * 1e6, side))
                out.flush()
                emit(fd, EV_ABS, ABS_HAT0X, value)
                emit(fd, EV_SYN, 0, 0)
                for port in a.port:
                    sock.sendto(("+" + side).encode(), ("127.0.0.1", port))
                time.sleep(0.12)
                emit(fd, EV_ABS, ABS_HAT0X, 0)
                emit(fd, EV_SYN, 0, 0)
                for port in a.port:
                    sock.sendto(("-" + side).encode(), ("127.0.0.1", port))
                time.sleep(a.gap - 0.12 + random.random() * 0.033)
    finally:
        fcntl.ioctl(fd, UI_DEV_DESTROY)
        os.close(fd)


if __name__ == "__main__":
    main()
