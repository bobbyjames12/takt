-- TAKT Edge Rails (Variant 04) — 410x502 Pure AMOLED Watchface for Redmi Watch 6 Lite
local root = lvgl.Object(nil, {
    w = 410, h = 502,
    bg_color = 0x000000, bg_opa = lvgl.OPA.COVER,
    border_width = 0, pad_all = 0
})
root:clear_flag(lvgl.FLAG.CLICKABLE)
root:add_flag(lvgl.FLAG.EVENT_BUBBLE)

local state = {
    screenOn = true,
    hour = 9, min = 41,
    day = 27, month = 12, dow = 0,
    bat = 84, hr = 0, steps = 0, stepProg = 0,
    temp = nil
}
local lastText = {}
local lastSrc = {}

local DAYS = {
    "ВОСКРЕСЕНЬЕ", "ПОНЕДЕЛЬНИК", "ВТОРНИК", "СРЕДА",
    "ЧЕТВЕРГ", "ПЯТНИЦА", "СУББОТА"
}
local MONTHS = {
    "ЯНВАРЯ", "ФЕВРАЛЯ", "МАРТА", "АПРЕЛЯ", "МАЯ", "ИЮНЯ",
    "ИЮЛЯ", "АВГУСТА", "СЕНТЯБРЯ", "ОКТЯБРЯ", "НОЯБРЯ", "ДЕКАБРЯ"
}

local bg = lvgl.Image(root, { src = SCRIPT_PATH .. "bg.png", x = 0, y = 0 })
bg:clear_flag(lvgl.FLAG.CLICKABLE)
bg:add_flag(lvgl.FLAG.EVENT_BUBBLE)

-- Dynamic left (Battery) and right (Steps) perimeter edge rails (y=142..360, h=218)
local RAIL_TOP = 142
local RAIL_H = 218

local railBat = lvgl.Object(root, {
    x = 26, y = RAIL_TOP, w = 6, h = RAIL_H,
    bg_color = 0x1CD760, bg_opa = lvgl.OPA.COVER,
    radius = 3, border_width = 0, pad_all = 0
})
railBat:clear_flag(lvgl.FLAG.CLICKABLE)
railBat:add_flag(lvgl.FLAG.EVENT_BUBBLE)

local railSteps = lvgl.Object(root, {
    x = 378, y = RAIL_TOP, w = 6, h = RAIL_H,
    bg_color = 0x15A0F0, bg_opa = lvgl.OPA.COVER,
    radius = 3, border_width = 0, pad_all = 0
})
railSteps:clear_flag(lvgl.FLAG.CLICKABLE)
railSteps:add_flag(lvgl.FLAG.EVENT_BUBBLE)

-- Crisp DIN Condensed digit sprites for HH:MM (72x148 each)
local function makeDigit(x, y)
    local img = lvgl.Image(root, { src = SCRIPT_PATH .. "d0.png", x = x, y = y })
    img:clear_flag(lvgl.FLAG.CLICKABLE)
    img:add_flag(lvgl.FLAG.EVENT_BUBBLE)
    return img
end

local imgH1 = makeDigit(46, 146)
local imgH2 = makeDigit(120, 146)
local imgM1 = makeDigit(218, 146)
local imgM2 = makeDigit(292, 146)

local function makeLabel(x, y, w, h, color, align)
    local lbl = lvgl.Label(root, {
        x = x, y = y, w = w, h = h,
        text = "--",
        text_color = color,
        text_align = align or lvgl.ALIGN.CENTER
    })
    lbl:clear_flag(lvgl.FLAG.CLICKABLE)
    lbl:add_flag(lvgl.FLAG.EVENT_BUBBLE)
    return lbl
end

local lblDow   = makeLabel(65, 54, 280, 26, 0x8B98A8)
local lblDate  = makeLabel(65, 84, 280, 30, 0xFFFFFF)
local lblTemp  = makeLabel(54, 318, 96, 36, 0xFFFFFF)
local lblHr    = makeLabel(158, 318, 94, 36, 0xFFFFFF)
local lblSteps = makeLabel(260, 318, 98, 36, 0xFFFFFF)
local lblBat   = makeLabel(168, 422, 74, 26, 0x1CD760)

local function setText(lbl, txt)
    if lastText[lbl] ~= txt then
        lastText[lbl] = txt
        lbl:set({ text = txt })
    end
end

local function setDigit(img, d)
    local src = SCRIPT_PATH .. "d" .. tostring(d) .. ".png"
    if lastSrc[img] ~= src then
        lastSrc[img] = src
        img:set({ src = src })
    end
end

local function formatSteps(n)
    if n >= 1000 then
        return string.format("%d %03d", n // 1000, n % 1000)
    end
    return tostring(n)
end

local function decodeInt(val, minV, maxV)
    if type(val) ~= "number" then return nil end
    if val < -100000 or val >= 0x7FFF0000 then return nil end
    local v = val // 256
    if v < minV or v > maxV then return nil end
    return v
end

local function updateRail(obj, pct, color)
    local p = pct
    if p < 0 then p = 0 end
    if p > 100 then p = 100 end
    local h = (RAIL_H * p) // 100
    if h < 6 and p > 0 then h = 6 end
    local y = RAIL_TOP + (RAIL_H - h)
    obj:set({ y = y, h = h, bg_color = color })
end

local function render()
    if not state.screenOn then return end

    setDigit(imgH1, (state.hour // 10) % 10)
    setDigit(imgH2, state.hour % 10)
    setDigit(imgM1, (state.min // 10) % 10)
    setDigit(imgM2, state.min % 10)

    local dow = DAYS[(state.dow % 7) + 1] or "--"
    local mon = MONTHS[state.month] or "--"
    setText(lblDow, dow)
    setText(lblDate, string.format("%d %s", state.day, mon))

    if state.temp ~= nil then
        local sign = state.temp > 0 and "+" or ""
        setText(lblTemp, string.format("%s%d°", sign, state.temp))
    else
        setText(lblTemp, "--°")
    end

    setText(lblHr, state.hr > 0 and tostring(state.hr) or "--")
    setText(lblSteps, formatSteps(state.steps))

    local batColor = state.bat <= 20 and 0xFF3B5C or 0x1CD760
    setText(lblBat, string.format("%d%%", state.bat))
    lblBat:set({ text_color = batColor })
    updateRail(railBat, state.bat, batColor)

    local sPct = state.stepProg
    if sPct <= 0 and state.steps > 0 then
        sPct = (state.steps * 100) // 10000
    end
    updateRail(railSteps, sPct, 0x15A0F0)
end

local function sub(key, fn)
    pcall(function()
        dataman.subscribe(key, root, function(_, val)
            fn(val)
            render()
        end)
    end)
    if dataman and dataman.get then
        local ok, v = pcall(dataman.get, key)
        if ok then fn(v) end
    end
end

sub("timeHour", function(v) local x = decodeInt(v, 0, 23); if x then state.hour = x end end)
sub("timeMinute", function(v) local x = decodeInt(v, 0, 59); if x then state.min = x end end)
sub("dateDay", function(v) local x = decodeInt(v, 1, 31); if x then state.day = x end end)
sub("dateMonth", function(v) local x = decodeInt(v, 1, 12); if x then state.month = x end end)
sub("dateWeek", function(v) local x = decodeInt(v, 0, 6); if x then state.dow = x end end)
sub("systemStatusBattery", function(v) local x = decodeInt(v, 0, 100); if x then state.bat = x end end)
sub("healthHeartRate", function(v) local x = decodeInt(v, 30, 230); if x then state.hr = x end end)
sub("healthStepCount", function(v) local x = decodeInt(v, 0, 200000); if x then state.steps = x end end)
sub("healthStepProgress", function(v) local x = decodeInt(v, 0, 100); if x then state.stepProg = x end end)
sub("weatherCurrentTemperature", function(v) local x = decodeInt(v, -60, 65); if x then state.temp = x end end)

function pageOnResume()
    state.screenOn = true
    render()
end

function pageOnPause()
    state.screenOn = false
end

function ScreenStateChangedCB(pre, now, _)
    state.screenOn = (now == 0)
    if state.screenOn then render() end
end

render()
