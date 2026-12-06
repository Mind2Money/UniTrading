package com.unitrading.chart.pine

// User-provided BigBeluga v6 adaptation, CC BY-NC-SA 4.0.
internal val fvgUserV6 = """
// This work is licensed under Creative Commons Attribution-NonCommercial-ShareAlike 4.0 International
// https://creativecommons.org/licenses/by-nc-sa/4.0/
// © BigBeluga
// Converted to Pine Script v6
//@version=6
indicator("FVG Order Blocks [BigBeluga] v6", overlay=true, max_boxes_count=500, max_lines_count=500, max_bars_back=2000)
int lookback = 2000
float filter = input.float(0.5, "Filter Gaps by %", minval=0, maxval=100, step=0.1)
bool show_imb = input.bool(true, "Fair Value Gaps", inline="1")
int box_amount = input.int(6, "Blocks Amount", minval=1, maxval=249)
bool show_broken = input.bool(false, "Broken Blocks")
bool show_signal = input.bool(false, "Order Blocks Signals")
color col_bull = input.color(#14be94, "Color +/-", inline="2")
color col_bear = input.color(color.rgb(194, 25, 25), "", inline="2")
var array<box> boxes1 = array.new<box>()
var array<box> boxes2 = array.new<box>()
var array<box> gap_boxes = array.new<box>()
int gap_limit = 499 - 2 * box_amount
float atr = ta.atr(200)
float filt_up = (low - high[2]) / low * 100
float filt_dn = (low[2] - high) / low[2] * 100
float max_up = ta.highest(filt_up, 200)
float max_dn = ta.highest(filt_dn, 200)
bool isBull_gap = barstate.isconfirmed and
     last_bar_index - bar_index < lookback and
     high[2] < low and
     high[2] < high[1] and
     low[2] < low and
     filt_up > filter
bool isBear_gap = barstate.isconfirmed and
     last_bar_index - bar_index < lookback and
     low[2] > high and
     low[2] > low[1] and
     high[2] > high and
     filt_dn > filter
if isBull_gap
    if show_imb
        while gap_boxes.size() >= gap_limit
            box.delete(gap_boxes.shift())
        box gap = box.new(left=bar_index-1, top=low, right=bar_index+5, bottom=high[2], border_color=na, border_width=0,
             bgcolor=color.from_gradient(filt_up, 0, max_up, color.new(chart.fg_color, 90), color.new(chart.fg_color, 70)),
             text=str.tostring(filt_up, format.percent), text_color=chart.fg_color)
        gap_boxes.push(gap)
    if not na(atr)
        box box1 = box.new(left=bar_index-1, top=high[2], right=bar_index+15, bottom=high[2]-atr, border_color=col_bull, border_width=1,
             bgcolor=color.from_gradient(filt_up, 0, max_up, color(na), color.new(col_bull, 70)),
             text=str.tostring(filt_up, format.percent), text_size=size.small, text_color=chart.fg_color, text_halign=text.align_right)
        boxes1.push(box1)
if isBear_gap
    if show_imb
        while gap_boxes.size() >= gap_limit
            box.delete(gap_boxes.shift())
        box gap = box.new(left=bar_index-1, top=low[2], right=bar_index+5, bottom=high, border_color=na, border_width=0,
             bgcolor=color.from_gradient(filt_dn, 0, max_dn, color.new(chart.fg_color, 90), color.new(chart.fg_color, 70)),
             text="-"+str.tostring(filt_dn, format.percent), text_color=chart.fg_color)
        gap_boxes.push(gap)
    if not na(atr)
        box box2 = box.new(left=bar_index-1, top=low[2]+atr, right=bar_index+15, bottom=low[2], border_color=col_bear, border_width=1,
             bgcolor=color.from_gradient(filt_dn, 0, max_dn, color(na), color.new(col_bear, 70)),
             text=str.tostring(filt_dn, format.percent), text_size=size.small, text_color=chart.fg_color, text_halign=text.align_right)
        boxes2.push(box2)
int i = 0
while i < boxes1.size()
    box box_id = boxes1.get(i)
    float top = box.get_top(box_id)
    float bottom = box.get_bottom(box_id)
    bool remove_box = false
    if high < bottom
        box.set_border_width(box_id, 0)
        box.set_bgcolor(box_id, color.new(chart.fg_color, 85))
        if not show_broken
            remove_box := true
    if not remove_box
        if low > top and low[1] <= top and not isBull_gap and show_signal
            label.new(bar_index-1, low[1], "︽", color=color(na), textcolor=col_bull, style=label.style_label_up)
        int j = 0
        while j < boxes1.size()
            if j != i
                box other_box = boxes1.get(j)
                float top1 = box.get_top(other_box)
                if top1 < top and top1 > bottom
                    remove_box := true
                    break
            j += 1
    if remove_box
        box.delete(box_id)
        boxes1.remove(i)
    else
        i += 1
int k = 0
while k < boxes2.size()
    box box_id = boxes2.get(k)
    float top = box.get_top(box_id)
    float bottom = box.get_bottom(box_id)
    bool remove_box = false
    if low > top
        box.set_border_width(box_id, 0)
        box.set_bgcolor(box_id, color.new(chart.fg_color, 85))
        if not show_broken
            remove_box := true
    if not remove_box
        if high < bottom and high[1] >= bottom and not isBear_gap and show_signal
            label.new(bar_index-1, high[1], "﹀", color=color(na), textcolor=col_bear, style=label.style_label_down)
        int j = 0
        while j < boxes2.size()
            if j != k
                box other_box = boxes2.get(j)
                float top1 = box.get_top(other_box)
                if top1 < top and top1 > bottom
                    remove_box := true
                    break
            j += 1
    if remove_box
        box.delete(box_id)
        boxes2.remove(k)
    else
        k += 1
while boxes1.size() > box_amount
    box.delete(boxes1.shift())
while boxes2.size() > box_amount
    box.delete(boxes2.shift())
if barstate.islast
    for box_id in boxes1
        box.set_right(box_id, bar_index + 15)
    for box_id in boxes2
        box.set_right(box_id, bar_index + 15)
""".trimIndent()
