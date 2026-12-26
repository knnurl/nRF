# road_monitor case

65 × 41 × 21 mm box for the bike's top tube, just behind the stem, plus a strap-on cradle
(37 mm high in all). It sits on the frame, not the handlebar: the heading, the wheelie
check and the road model all need that (spec section 1). Record training rides with the
case mounted where it will stay.

![views](views.png)

- `case.py`: the parametric model (CadQuery). It checks that nothing overlaps.
- `stl/`: ready to print, already lying the right way up.
- `step/`: for editing in other CAD programs; `assembly.step` has all parts in place.

## 1. Measure, then test the fit

The sizes at the top of `case.py` (**MEASURE**) are typical values from data sheets and
shops, not your parts. The display board varies most: measure its round part, the length
over the pin tab, and the thickness. Then:

```
python -m venv caseenv
caseenv\Scripts\pip install cadquery trimesh pillow
caseenv\Scripts\python case\case.py
```

Print **`fit_test.stl`** first (about 6 cm³) and try the display, the XIAO, a USB-C plug, the
switch, a button cap and one insert. Correct the numbers, run the script again, then
print the rest.

## 2. Print

PETG or ASA (PLA softens in the sun), 0.2 mm layers, 4 walls, no supports.

| File | Notes |
|---|---|
| `base`, `lid`, `cradle` | the lid prints face down: use a clean, smooth plate |
| `button_plate`, `cap_A`, `cap_B` | small parts: print together, slowly |

## 3. Parts to buy

| Part | Qty |
|---|---|
| M3 × 20 mm button-head screw | 4 |
| M3 heat-set insert, 4.6 mm outside, 5 mm long | 4 |
| M2 × 6 mm self-tapping screw | 1 |
| 6 × 6 mm tactile switch, 4.3 mm high | 2 |
| SS12D00 slide switch | 1 |
| 802030 LiPo **with protection board** | 1 |
| Hook-and-loop strap, 12 mm wide | 2 |
| Self-adhesive rubber strip for the groove, neutral-cure silicone | – |

## 4. Assemble

1. Melt the inserts into the four posts of the lid.
2. Solder flat wires to the display (remove or cut down its pin header), with its tab
   pointing to the buttons. Set it in the lid's ring and fix it with small dabs of
   neutral-cure silicone.
3. Put the caps in the lid (A: dot, left; B: bar, right), the tactile switches in the
   button plate, and screw the plate to the lid with the M2 screw. Both buttons should
   click.
4. Lay the XIAO **chips down** on its ledges with the USB-C in the right-hand opening.
   Fix its corners with silicone or hot glue: it must not rattle, or the sensor measures
   the rattle.
5. Slide switch behind the left wall, wired into the battery's **red** wire. Check the
   polarity before soldering to BAT+ and BAT−.
6. Wires as in the main README (button B on D0). Battery in the rear bay; no screw or
   solder point may press on it.
7. Close the lid, screws up through cradle and base. Straps through the two channels and
   around the tube.

**Reset with the case closed:** double-press through the pinhole underneath, with a paper clip
(the port is on the right; the hole is just behind it).

## Limits

- Splash-resistant at best: grease the seam and cover the USB port in rain.
- The XIAO's LED is hidden inside, so the recording label can't be seen.
- Never printed yet. If the display's picture is upside down for the rider, that is a
  one-line change in the firmware.
