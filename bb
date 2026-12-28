--=====================================================================
-- Multi-Waypoint HUD + Actions (key HOLD + click + text) + Save + Auto-Loop + Server Hop
-- PATCH v3.6: server hop MIN_PLAYERS + сортировка по убыванию (самые населённые первыми)
--=====================================================================

local Players             = game:GetService("Players")
local RunService          = game:GetService("RunService")
local UserInputService    = game:GetService("UserInputService")
local VirtualInputManager = game:GetService("VirtualInputManager")
local GuiService          = game:GetService("GuiService")
local HttpService         = game:GetService("HttpService")
local TeleportService     = game:GetService("TeleportService")
local player = Players.LocalPlayer

local playerGui = player:WaitForChild("PlayerGui")
local old = playerGui:FindFirstChild("CoordHUD")
if old then old:Destroy() end

local STATE_FILE  = "coordhud_state.json"
local SCRIPT_FILE = "coordhud_script.lua"

local gui

--=====================================================================
-- STATE
--=====================================================================
local HOLD_CYCLE = { 0.05, 0.15, 0.3, 0.5, 1.0, 2.0, 5.0 }
local HOLD_LABEL = { "50ms", "150ms", "0.3s", "0.5s", "1s", "2s", "5s" }

local S = {
    points = {},
    currentKey = Enum.KeyCode.E,
    currentKeyHoldIdx = 1,
    currentKeyHold = 0.05,
    currentEnter = true,
    currentMouseScreen = nil,
    currentMouseWorld  = nil,
    currentMouseIsUI = false,
    currentClickType   = "left",
    pickArmMode = false,
    tourActive = false,
    tourIndex = 1,
    flyActive = false,
    flyTarget = nil,
    flyTargetCF = nil,
    flyOnArrive = nil,
    bv = nil,
    arrivalDist = 1.0,
    maxSpeed = 500,
    tourDelay = 0.08,
    keyDelay = 0.12,
    charDelay = 0.02,
    clickDelay = 0.12,
    rebindMode = false,
    debug = true,
    autoLoop = false,
    hopAfterTour = false,
    autoTourStarted = false,
    selfSource = nil,
    _camLocked = false,
    _savedCamFov = nil,
    _hudWasEnabledBeforeClick = nil,
    _lastAbsX = 0,
    _lastAbsY = 0,
}

local function getRoot()
    local char = player.Character
    if not char then return nil end
    return char:FindFirstChild("HumanoidRootPart")
end

local function dprint(...)
    if S.debug then print("[CoordHUD]", ...) end
end

local function getGuiInset()
    local inset = Vector2.new(0, 36)
    pcall(function() inset = GuiService:GetGuiInset() end)
    return inset
end

--=====================================================================
-- CFrame <-> Table
--=====================================================================
local function cfToTable(cf)
    if not cf then return nil end
    local x,y,z, r00,r01,r02, r10,r11,r12, r20,r21,r22 = cf:GetComponents()
    return {x,y,z, r00,r01,r02, r10,r11,r12, r20,r21,r22}
end

local function tableToCF(t)
    if type(t) ~= "table" or #t < 12 then return nil end
    local ok, cf = pcall(function()
        return CFrame.new(t[1],t[2],t[3], t[4],t[5],t[6], t[7],t[8],t[9], t[10],t[11],t[12])
    end)
    if ok then return cf end
    return nil
end

--=====================================================================
-- КЛАВИАТУРА
--=====================================================================
local charShiftMap = {
    ["!"]="1", ["@"]="2", ["#"]="3", ["$"]="4", ["%"]="5",
    ["^"]="6", ["&"]="7", ["*"]="8", ["("]="9", [")"]="0",
    ["_"]="-", ["+"]="=", ["{"]="[", ["}"]="]", ["|"]="\\",
    [":"]=";", ['"']="'", ["<"]=",", [">"]=".", ["?"]="/",
    ["~"]="`",
}
local digitMap = {
    ["0"]=Enum.KeyCode.Zero, ["1"]=Enum.KeyCode.One, ["2"]=Enum.KeyCode.Two,
    ["3"]=Enum.KeyCode.Three, ["4"]=Enum.KeyCode.Four, ["5"]=Enum.KeyCode.Five,
    ["6"]=Enum.KeyCode.Six, ["7"]=Enum.KeyCode.Seven, ["8"]=Enum.KeyCode.Eight,
    ["9"]=Enum.KeyCode.Nine,
}
local symMap = {
    [" "]=Enum.KeyCode.Space, ["."]=Enum.KeyCode.Period, [","]=Enum.KeyCode.Comma,
    ["/"]=Enum.KeyCode.Slash, ["-"]=Enum.KeyCode.Minus, ["="]=Enum.KeyCode.Equals,
    ["["]=Enum.KeyCode.LeftBracket, ["]"]=Enum.KeyCode.RightBracket,
    ["\\"]=Enum.KeyCode.BackSlash, [";"]=Enum.KeyCode.Semicolon,
    ["'"]=Enum.KeyCode.Quote, ["`"]=Enum.KeyCode.Backquote,
}

local function charToKey(ch)
    if ch:match("%u") then return Enum.KeyCode[ch], true end
    if ch:match("%l") then return Enum.KeyCode[ch:upper()], false end
    if digitMap[ch] then return digitMap[ch], false end
    if symMap[ch]   then return symMap[ch], false end
    if charShiftMap[ch] then
        local bc = charToKey(charShiftMap[ch])
        if bc then return bc, true end
    end
    return nil, false
end

local function sendKey(keyCode, down)
    if VirtualInputManager then
        local ok = pcall(function()
            VirtualInputManager:SendKeyEvent(down, keyCode, false, game)
        end)
        if ok then return true end
    end
    if down and keypress then
        pcall(function() keypress(keyCode) end); return true
    elseif not down and keyrelease then
        pcall(function() keyrelease(keyCode) end); return true
    end
    return false
end

local function pressKey(keyCode, holdTime)
    holdTime = holdTime or 0.05
    sendKey(keyCode, true)
    task.wait(holdTime)
    sendKey(keyCode, false)
end

local function typeString(text)
    for i = 1, #text do
        local ch = text:sub(i, i)
        local keyCode, needShift = charToKey(ch)
        if keyCode then
            if needShift then sendKey(Enum.KeyCode.LeftShift, true) end
            sendKey(keyCode, true)
            task.wait(S.charDelay)
            sendKey(keyCode, false)
            if needShift then sendKey(Enum.KeyCode.LeftShift, false) end
            task.wait(S.charDelay)
        end
    end
end

--=====================================================================
-- GUI LOOKUP
--=====================================================================
local function findTextBoxAtScreen(absX, absY)
    local found = nil
    pcall(function()
        local objs = playerGui:GetGuiObjectsAtPosition(absX, absY)
        if objs then
            for _, o in ipairs(objs) do
                if o:IsA("TextBox") then found = o; return end
            end
        end
    end)
    if found then return found end
    pcall(function()
        for _, sg in ipairs(playerGui:GetChildren()) do
            if sg:IsA("ScreenGui") and sg.Enabled then
                local ok, objs = pcall(function() return sg:GetGuiObjectsAtPosition(absX, absY) end)
                if ok and objs then
                    for _, o in ipairs(objs) do
                        if o:IsA("TextBox") then found = o; return end
                    end
                end
            end
        end
    end)
    return found
end

local function hasGuiAtScreen(absX, absY)
    local has = false
    pcall(function()
        local objs = playerGui:GetGuiObjectsAtPosition(absX, absY)
        if objs and #objs > 0 then has = true end
    end)
    if has then return true end
    pcall(function()
        for _, sg in ipairs(playerGui:GetChildren()) do
            if sg:IsA("ScreenGui") and sg.Enabled then
                local ok, objs = pcall(function() return sg:GetGuiObjectsAtPosition(absX, absY) end)
                if ok and objs and #objs > 0 then has = true; return end
            end
        end
    end)
    return has
end

local function getFocusedTextBox()
    local found = nil
    pcall(function()
        for _, sg in ipairs(playerGui:GetChildren()) do
            if sg:IsA("ScreenGui") and sg.Enabled then
                for _, d in ipairs(sg:GetDescendants()) do
                    if d:IsA("TextBox") and d:IsFocused() then
                        found = d; return
                    end
                end
            end
        end
    end)
    return found
end

local function listVisibleTextBoxes()
    local list = {}
    pcall(function()
        for _, sg in ipairs(playerGui:GetChildren()) do
            if sg:IsA("ScreenGui") and sg.Enabled then
                for _, d in ipairs(sg:GetDescendants()) do
                    if d:IsA("TextBox") and d.Visible then
                        local pos, sz, focused, editable
                        pcall(function()
                            pos = d.AbsolutePosition
                            sz = d.AbsoluteSize
                            focused = d:IsFocused()
                            editable = d.TextEditable
                        end)
                        table.insert(list, {
                            obj = d, pos = pos, size = sz,
                            focused = focused, editable = editable,
                            name = d.Name,
                        })
                    end
                end
            end
        end
    end)
    return list
end

local function findAnyTextBox(absX, absY)
    local tb = findTextBoxAtScreen(absX, absY)
    if tb then return tb, "hit" end
    tb = getFocusedTextBox()
    if tb then return tb, "focused" end
    local boxes = listVisibleTextBoxes()
    local best, bestDist = nil, 200
    for _, b in ipairs(boxes) do
        if b.pos and b.size then
            local cx = b.pos.X + b.size.X / 2
            local cy = b.pos.Y + b.size.Y / 2
            local d = math.sqrt((cx - absX)^2 + (cy - absY)^2)
            if d < bestDist then
                bestDist = d
                best = b.obj
            end
        end
    end
    if best then return best, "nearest(" .. math.floor(bestDist) .. "px)" end
    for _, b in ipairs(boxes) do
        if b.editable then return b.obj, "any_editable" end
    end
    return nil, "none"
end

local function setTextBoxValue(tb, value)
    if not tb then return false, "no_tb" end
    pcall(function()
        if not tb:IsFocused() then tb:CaptureFocus() end
    end)
    task.wait(0.04)

    pcall(function() tb.Text = value end)
    task.wait(0.05)
    local actual = ""
    pcall(function() actual = tb.Text end)
    if actual == value then
        dprint("setText: direct OK")
        task.wait(0.02)
        pcall(function() tb:ReleaseFocus() end)
        return true, "direct"
    end

    dprint("setText: direct failed (got: '" .. tostring(actual) .. "'), try append")
    pcall(function() tb.Text = "" end)
    task.wait(0.03)
    for i = 1, #value do
        local ch = value:sub(i, i)
        pcall(function() tb.Text = tb.Text .. ch end)
        task.wait(0.02)
    end
    task.wait(0.05)
    pcall(function() actual = tb.Text end)
    if actual == value then
        dprint("setText: append OK")
        pcall(function() tb:ReleaseFocus() end)
        return true, "append"
    end

    dprint("setText: append failed (got: '" .. tostring(actual) .. "'), try VIM")
    pcall(function() tb:CaptureFocus() end)
    task.wait(0.05)
    typeString(value)
    task.wait(0.1)
    pcall(function() actual = tb.Text end)
    pcall(function() tb:ReleaseFocus() end)
    return actual == value, "vim(got:'" .. tostring(actual) .. "')"
end

--=====================================================================
-- MOUSE CAPTURE
--=====================================================================
local function captureMouseAtCursor()
    local loc = UserInputService:GetMouseLocation()
    local inset = getGuiInset()
    local vp = Vector2.new(loc.X - inset.X, loc.Y - inset.Y)
    local isUI = hasGuiAtScreen(loc.X, loc.Y)

    local world = nil
    if not isUI then
        local cam = workspace.CurrentCamera
        if cam then
            local ok, ray = pcall(function() return cam:ViewportPointToRay(vp.X, vp.Y) end)
            if ok and ray then
                local params = RaycastParams.new()
                params.FilterType = Enum.RaycastFilterType.Exclude
                local filter = {}
                if player.Character then table.insert(filter, player.Character) end
                params.FilterDescendantsInstances = filter
                params.IgnoreWater = true
                local okHit, result = pcall(function()
                    return workspace:Raycast(ray.Origin, ray.Direction * 1000, params)
                end)
                if okHit and result then world = result.Position end
            end
        end
    end
    return vp, world, isUI
end

--=====================================================================
-- CLICK
--=====================================================================
local function resolveClickPos(pt)
    if pt.mouseScreen then return pt.mouseScreen end
    if pt.mouseWorld then
        local cam = workspace.CurrentCamera
        if cam then
            local ok, sp, onScreen = pcall(function() return cam:WorldToScreenPoint(pt.mouseWorld) end)
            if ok and sp and onScreen then
                return Vector2.new(sp.X, sp.Y)
            end
        end
    end
    return nil
end

local function tryMoveCursor(x, y)
    if type(mousemoveabs) ~= "function" then return false end
    local ok = pcall(function() mousemoveabs(x, y) end)
    if not ok then return false end
    task.wait(0.03)
    local m = player:GetMouse()
    if math.abs(m.X - x) <= 4 and math.abs(m.Y - y) <= 4 then
        return true
    end
    local inset = getGuiInset()
    pcall(function() mousemoveabs(x + inset.X, y + inset.Y) end)
    task.wait(0.03)
    local m2 = player:GetMouse()
    if math.abs(m2.X - x) <= 4 and math.abs(m2.Y - y) <= 4 then
        return true
    end
    return false
end

local function fireReturnKey()
    if VirtualInputManager then
        pcall(function()
            VirtualInputManager:SendKeyEvent(true, Enum.KeyCode.Return, false, game)
        end)
        task.wait(0.03)
        pcall(function()
            VirtualInputManager:SendKeyEvent(false, Enum.KeyCode.Return, false, game)
        end)
    end
    if type(keypress) == "function" then
        task.wait(0.02)
        pcall(function() keypress(Enum.KeyCode.Return) end)
    elseif type(keydown) == "function" and type(keyup) == "function" then
        task.wait(0.02)
        pcall(function() keydown(Enum.KeyCode.Return) end)
        task.wait(0.03)
        pcall(function() keyup(Enum.KeyCode.Return) end)
    end
end

local function executeClick(pt)
    if not pt.clickType or pt.clickType == "none" then return nil end
    local pos = resolveClickPos(pt)
    if not pos then
        dprint("click skipped: no pos")
        return nil
    end

    local x = math.floor(pos.X)
    local y = math.floor(pos.Y)
    local inset = getGuiInset()
    local absX = math.floor(x + inset.X)
    local absY = math.floor(y + inset.Y)

    S._lastAbsX = absX
    S._lastAbsY = absY

    if gui then
        S._hudWasEnabledBeforeClick = gui.Enabled
        gui.Enabled = false
    end
    task.wait(0.05)

    local cursorOk = tryMoveCursor(x, y)
    local targetTextBox = findTextBoxAtScreen(absX, absY)

    local isRight = pt.clickType == "right"
    local clicks = (pt.clickType == "double") and 2 or 1
    local btn = isRight and 2 or 1

    for i = 1, clicks do
        pcall(function()
            VirtualInputManager:SendMouseButtonEvent(x, y, btn, true, game, 0)
        end)
        task.wait(0.04)
        pcall(function()
            VirtualInputManager:SendMouseButtonEvent(x, y, btn, false, game, 0)
        end)
        if clicks > 1 then task.wait(0.08) end
    end

    task.wait(0.05)

    if targetTextBox and not isRight then
        local focused = false
        pcall(function() focused = targetTextBox:IsFocused() end)
        if not focused then
            pcall(function() targetTextBox:CaptureFocus() end)
            dprint("TextBox CaptureFocus fallback")
        end
    end

    if not targetTextBox then
        task.wait(0.03)
        targetTextBox = getFocusedTextBox()
        if targetTextBox then
            dprint("found focused TextBox after click: " .. (targetTextBox.Name or "?"))
        end
    end

    task.wait(0.05)

    dprint(string.format("click vp=(%d,%d) abs=(%d,%d) cursorOk=%s type=%s box=%s",
        x, y, absX, absY, tostring(cursorOk), pt.clickType,
        targetTextBox and (targetTextBox.Name or "yes") or "no"))

    return targetTextBox
end

--=====================================================================
-- ARRIVAL VIEW
--=====================================================================
local function applyArrivalView(pt, cur)
    if not cur then return end
    local cam = workspace.CurrentCamera
    local targetCF = pt.cf or CFrame.new(pt.pos)
    pcall(function()
        cur.CFrame = targetCF
        cur.AssemblyLinearVelocity = Vector3.zero
        cur.AssemblyAngularVelocity = Vector3.zero
    end)
    if cam and pt.camCF then
        S._savedCamFov = cam.FieldOfView
        S._camLocked = true
        cam.CameraType = Enum.CameraType.Scriptable
        cam.CFrame = pt.camCF
        if type(pt.fov) == "number" then cam.FieldOfView = pt.fov end
    end
end

local function restoreArrivalCamera()
    if not S._camLocked then return end
    S._camLocked = false
    local cam = workspace.CurrentCamera
    if cam then
        cam.CameraType = Enum.CameraType.Custom
        if type(S._savedCamFov) == "number" then cam.FieldOfView = S._savedCamFov end
    end
end

--=====================================================================
-- EXECUTE ACTION
--=====================================================================
local function executeAction(pt)
    if pt.key then
        dprint("key", pt.key.Name, "hold=" .. (pt.keyHold or 0.05) .. "s")
        pressKey(pt.key, pt.keyHold or 0.05)
        task.wait(S.keyDelay)
    end

    local textBoxRef = nil
    if pt.clickType and pt.clickType ~= "none" and (pt.mouseScreen or pt.mouseWorld) then
        textBoxRef = executeClick(pt)
        task.wait(S.clickDelay)
    end

    if pt.text and #pt.text > 0 then
        local absX = S._lastAbsX or 0
        local absY = S._lastAbsY or 0

        local tb = textBoxRef
        local method = tb and "click_ref" or nil
        if not tb then
            local deadline = os.clock() + 1.0
            while os.clock() < deadline and not tb do
                task.wait(0.06)
                tb, method = findAnyTextBox(absX, absY)
            end
        end

        local boxes = listVisibleTextBoxes()
        dprint("visible TextBoxes:", #boxes)
        for i, b in ipairs(boxes) do
            dprint(string.format("  [%d] name='%s' pos=(%d,%d) size=(%d,%d) focus=%s editable=%s",
                i, tostring(b.name),
                b.pos and math.floor(b.pos.X) or -1,
                b.pos and math.floor(b.pos.Y) or -1,
                b.size and math.floor(b.size.X) or -1,
                b.size and math.floor(b.size.Y) or -1,
                tostring(b.focused), tostring(b.editable)))
        end

        if tb then
            local ok, how = setTextBoxValue(tb, pt.text)
            dprint(string.format("text set: ok=%s how=%s tb='%s' method=%s",
                tostring(ok), tostring(how), tostring(tb.Name or "?"), tostring(method)))
        else
            dprint("no TextBox found after 1.0s poll, fallback VIM typing")
            typeString(pt.text)
            task.wait(0.1)
        end
    end

    if pt.enter and pt.text and #pt.text > 0 then
        if textBoxRef then
            pcall(function() textBoxRef:CaptureFocus() end)
            task.wait(0.04)
        end
        fireReturnKey()
        task.wait(0.08)
    end

    if gui and S._hudWasEnabledBeforeClick ~= nil then
        gui.Enabled = S._hudWasEnabledBeforeClick
        S._hudWasEnabledBeforeClick = nil
    end
end

--=====================================================================
-- FLIGHT
--=====================================================================
local function stopFly()
    S.flyActive = false; S.flyTarget = nil; S.flyTargetCF = nil; S.flyOnArrive = nil
    if S.bv then pcall(function() S.bv:Destroy() end); S.bv = nil end
    local hrp = getRoot()
    if hrp then
        for _, c in ipairs(hrp:GetChildren()) do
            if type(c.Name) == "string" and string.find(c.Name, "CoordHUD", 1, true) then
                pcall(function() c:Destroy() end)
            end
        end
        pcall(function()
            hrp.AssemblyLinearVelocity = Vector3.zero
            hrp.AssemblyAngularVelocity = Vector3.zero
        end)
    end
end

local function startFly(targetPos, targetCF, onArrive)
    stopFly()
    local hrp = getRoot()
    if not hrp then return false end
    for _, c in ipairs(hrp:GetChildren()) do
        local cls = c.ClassName
        if (cls == "BodyVelocity" or cls == "BodyGyro" or cls == "LinearVelocity" or cls == "AlignPosition")
           and string.find(c.Name, "ButuzHub", 1, true) then
            pcall(function() c:Destroy() end)
        end
    end
    hrp.Anchored = false
    local bv = Instance.new("BodyVelocity")
    bv.Name = "CoordHUD_FlyVelocity"
    bv.MaxForce = Vector3.new(1e6, 1e6, 1e6)
    bv.Velocity = Vector3.zero
    bv.Parent = hrp
    S.bv = bv; S.flyActive = true; S.flyTarget = targetPos
    S.flyTargetCF = targetCF; S.flyOnArrive = onArrive
    return true
end

--=====================================================================
-- SAVE / LOAD
--=====================================================================
local function canSave()
    return type(writefile) == "function" and type(isfile) == "function" and type(readfile) == "function"
end

local function saveState()
    if not canSave() then return false end
    local data = {
        autoLoop = S.autoLoop,
        hopAfterTour = S.hopAfterTour,
        currentKeyName = S.currentKey and S.currentKey.Name or nil,
        currentKeyHold = S.currentKeyHold,
        currentEnter = S.currentEnter,
        currentClickType = S.currentClickType,
        points = {},
    }
    for _, pt in ipairs(S.points) do
        table.insert(data.points, {
            x = pt.pos.X, y = pt.pos.Y, z = pt.pos.Z,
            cf = cfToTable(pt.cf),
            camCF = cfToTable(pt.camCF),
            fov = pt.fov,
            keyName = pt.key and pt.key.Name or nil,
            keyHold = pt.keyHold or 0.05,
            text = pt.text or "",
            enter = pt.enter == true,
            clickScreenX = pt.mouseScreen and pt.mouseScreen.X or nil,
            clickScreenY = pt.mouseScreen and pt.mouseScreen.Y or nil,
            clickWorldX = pt.mouseWorld and pt.mouseWorld.X or nil,
            clickWorldY = pt.mouseWorld and pt.mouseWorld.Y or nil,
            clickWorldZ = pt.mouseWorld and pt.mouseWorld.Z or nil,
            clickIsUI = pt.mouseIsUI == true,
            clickType = pt.clickType or "left",
        })
    end
    local ok, encoded = pcall(function() return HttpService:JSONEncode(data) end)
    if not ok or not encoded then return false end
    local ok2 = pcall(writefile, STATE_FILE, encoded)
    return ok2
end

local function loadState()
    if not canSave() then return false end
    if not isfile(STATE_FILE) then return false end
    local ok, raw = pcall(readfile, STATE_FILE)
    if not ok or type(raw) ~= "string" or #raw == 0 then return false end
    local ok2, data = pcall(function() return HttpService:JSONDecode(raw) end)
    if not ok2 or type(data) ~= "table" then return false end

    S.points = {}
    if type(data.points) == "table" then
        for _, p in ipairs(data.points) do
            if type(p.x) == "number" and type(p.y) == "number" and type(p.z) == "number" then
                local key = nil
                if type(p.keyName) == "string" then
                    local kc = Enum.KeyCode[p.keyName]
                    if kc then key = kc end
                end
                local mouseScreen, mouseWorld
                if type(p.clickScreenX) == "number" and type(p.clickScreenY) == "number" then
                    mouseScreen = Vector2.new(p.clickScreenX, p.clickScreenY)
                end
                if type(p.clickWorldX) == "number" and type(p.clickWorldY) == "number" and type(p.clickWorldZ) == "number" then
                    mouseWorld = Vector3.new(p.clickWorldX, p.clickWorldY, p.clickWorldZ)
                end
                table.insert(S.points, {
                    pos = Vector3.new(p.x, p.y, p.z),
                    cf = tableToCF(p.cf) or CFrame.new(p.x, p.y, p.z),
                    camCF = tableToCF(p.camCF),
                    fov = type(p.fov) == "number" and p.fov or nil,
                    key = key,
                    keyHold = type(p.keyHold) == "number" and p.keyHold or 0.05,
                    text = type(p.text) == "string" and p.text or "",
                    enter = p.enter == true,
                    mouseScreen = mouseScreen,
                    mouseWorld = mouseWorld,
                    mouseIsUI = p.clickIsUI == true,
                    clickType = type(p.clickType) == "string" and p.clickType or "left",
                })
            end
        end
    end

    S.autoLoop = data.autoLoop == true
    S.hopAfterTour = data.hopAfterTour == true
    if type(data.currentKeyName) == "string" then
        local kc = Enum.KeyCode[data.currentKeyName]
        if kc then S.currentKey = kc end
    end
    if type(data.currentKeyHold) == "number" then S.currentKeyHold = data.currentKeyHold end
    if data.currentEnter ~= nil then S.currentEnter = data.currentEnter == true end
    if type(data.currentClickType) == "string" then S.currentClickType = data.currentClickType end
    dprint("state loaded:", #S.points, "points, autoLoop=", S.autoLoop, "hop=", S.hopAfterTour)
    return true
end

--=====================================================================
-- SELF-SOURCE SAVE
--=====================================================================
do
    pcall(function()
        local info = debug and debug.getinfo and debug.getinfo(1, "s")
        if info and info.source and info.source:sub(1,1) == "@" then
            local fn = info.source:sub(2)
            if type(isfile) == "function" and isfile(fn) then
                local content = readfile(fn)
                if content then S.selfSource = content end
            end
        end
    end)
    if S.selfSource and type(writefile) == "function" then
        pcall(writefile, SCRIPT_FILE, S.selfSource)
        dprint("self-source saved to", SCRIPT_FILE)
    end
end

--=====================================================================
-- QUEUE AUTO-REJOIN
--=====================================================================
local function queueAutoRejoin()
    if not S.autoLoop then return end

    if type(isfile) ~= "function" or not isfile(SCRIPT_FILE) then
        dprint("auto-rejoin: script file '" .. SCRIPT_FILE .. "' missing")
        return false
    end

    local stub = 'local ok, f = pcall(function() return loadstring(readfile("'
        .. SCRIPT_FILE .. '")) end) if ok and f then pcall(f) end'

    local queued = false
    if syn and type(syn.queue_on_teleport) == "function" then
        local ok = pcall(syn.queue_on_teleport, stub)
        if ok then queued = true; dprint("queued via syn.queue_on_teleport") end
    end
    if not queued and type(queue_on_teleport) == "function" then
        local ok = pcall(queue_on_teleport, stub)
        if ok then queued = true; dprint("queued via queue_on_teleport") end
    end
    if not queued and type(queueteleport) == "function" then
        local ok = pcall(queueteleport, stub)
        if ok then queued = true; dprint("queued via queueteleport") end
    end

    if not queued then
        dprint("queue_on_teleport unavailable on this executor")
    end
    return queued
end

--=====================================================================
-- SERVER HOP (v3.6 — MIN_PLAYERS + сортировка по убыванию)
--=====================================================================
local function serverHop()
    local placeId = game.PlaceId
    local curJobId = game.JobId
    local MIN_PLAYERS = 5   -- минимум игроков на сервере (не заходить на маленькие)
    dprint("=== server hop START, placeId=" .. tostring(placeId) .. " curJob=" .. curJobId)

    local failed, failReason, conn = false, nil, nil
    pcall(function()
        conn = TeleportService.TeleportInitFailed:Connect(function(plr, result, err)
            if plr == player then
                failed = true
                failReason = tostring(result) .. " / " .. tostring(err)
                dprint("TeleportInitFailed: " .. tostring(result) .. " / " .. tostring(err))
            end
        end)
    end)
    local function disconnectListener()
        if conn then pcall(function() conn:Disconnect() end); conn = nil end
    end

    local function fetchServerList()
        local url = "https://games.roblox.com/v1/games/" .. placeId
            .. "/servers/Public?sortOrder=Asc&limit=100&_=" .. tostring(math.random(100000, 999999))
        local ok, resp = pcall(function() return game:HttpGet(url) end)
        if not ok or type(resp) ~= "string" or #resp == 0 then
            dprint("fetchServerList: httpGet failed")
            return nil
        end
        if resp:find("TooManyRequests", 1, true) then
            dprint("fetchServerList: rate limited")
            return "rate"
        end
        if resp:sub(1, 1) ~= "{" then
            dprint("fetchServerList: not JSON: " .. resp:sub(1, 60))
            return nil
        end
        local ok2, data = pcall(function() return HttpService:JSONDecode(resp) end)
        if ok2 and type(data) == "table" and type(data.data) == "table" then
            return data
        end
        dprint("fetchServerList: jsonDecode failed")
        return nil
    end

    local serverToJoin = nil
    for attempt = 1, 3 do
        local data = fetchServerList()
        if data == "rate" then
            dprint("attempt " .. attempt .. ": rate limited, wait 3s")
            task.wait(3)
        elseif data then
            -- 1) Серверы с >= MIN_PLAYERS игроков
            local servers = {}
            for _, srv in ipairs(data.data) do
                if type(srv) == "table" and type(srv.id) == "string"
                   and srv.id ~= curJobId
                   and type(srv.playing) == "number"
                   and type(srv.maxPlayers) == "number"
                   and srv.playing < srv.maxPlayers - 1
                   and srv.playing >= MIN_PLAYERS then
                    table.insert(servers, srv)
                end
            end

            -- 2) Если не нашли — fallback на любые (кроме полных)
            if #servers == 0 then
                dprint("attempt " .. attempt .. ": no servers with >=" .. MIN_PLAYERS
                    .. " players, fallback to any")
                for _, srv in ipairs(data.data) do
                    if type(srv) == "table" and type(srv.id) == "string"
                       and srv.id ~= curJobId
                       and type(srv.playing) == "number"
                       and type(srv.maxPlayers) == "number"
                       and srv.playing < srv.maxPlayers - 1 then
                        table.insert(servers, srv)
                    end
                end
            end

            -- 3) Сортируем по УБЫВАНИЮ: самые населённые первыми
            table.sort(servers, function(a, b) return a.playing > b.playing end)

            if #servers > 0 then
                local pool = math.min(#servers, 5)
                serverToJoin = servers[math.random(1, pool)]
                dprint("attempt " .. attempt .. ": found " .. #servers .. " servers, pick "
                    .. serverToJoin.id .. " (" .. serverToJoin.playing .. "/" .. serverToJoin.maxPlayers .. ")")
                break
            else
                dprint("attempt " .. attempt .. ": no available servers in list")
            end
        end
        if attempt < 3 then task.wait(1.5) end
    end

    local function tryTeleport(actionName, doCall)
        failed = false
        failReason = nil
        local okCall = pcall(doCall)
        if not okCall then
            dprint(actionName .. ": call threw error")
            return false
        end
        task.wait(1)
        if failed then
            dprint(actionName .. ": failed fast - " .. tostring(failReason))
            return false
        end
        local deadline = os.clock() + 3
        while os.clock() < deadline do
            task.wait(0.25)
            if failed then
                dprint(actionName .. ": failed after wait - " .. tostring(failReason))
                return false
            end
        end
        dprint(actionName .. ": no failure signal, assume success")
        return true
    end

    if serverToJoin then
        local ok = tryTeleport("TeleportToPlaceInstance", function()
            TeleportService:TeleportToPlaceInstance(placeId, serverToJoin.id, player)
        end)
        if ok then disconnectListener(); return true end
        task.wait(2)
    end

    dprint("fallback: Teleport(placeId)")
    local ok2 = tryTeleport("Teleport(placeId)", function()
        TeleportService:Teleport(placeId, player)
    end)
    disconnectListener()
    return ok2
end

--=====================================================================
-- GUI
--=====================================================================
local W, H = 420, 580

gui = Instance.new("ScreenGui")
gui.Name = "CoordHUD"; gui.ResetOnSpawn = false
gui.ZIndexBehavior = Enum.ZIndexBehavior.Sibling
gui.Parent = playerGui

local frame = Instance.new("Frame")
frame.Size = UDim2.new(0, W, 0, H)
frame.Position = UDim2.new(0, 40, 0, 40)
frame.BackgroundColor3 = Color3.fromRGB(18, 18, 24)
frame.BackgroundTransparency = 0.1
frame.BorderSizePixel = 0
frame.Parent = gui
Instance.new("UICorner", frame).CornerRadius = UDim.new(0, 10)

local stroke = Instance.new("UIStroke")
stroke.Color = Color3.fromRGB(0, 195, 255); stroke.Thickness = 1.5
stroke.Transparency = 0.35; stroke.Parent = frame

local title = Instance.new("TextLabel")
title.Size = UDim2.new(1, 0, 0, 26)
title.BackgroundColor3 = Color3.fromRGB(26, 26, 34)
title.BackgroundTransparency = 0.3
title.BorderSizePixel = 0
title.Text = "  📍 WAYPOINTS · HOP LOOP"
title.TextColor3 = Color3.fromRGB(0, 195, 255)
title.Font = Enum.Font.GothamBold; title.TextSize = 12
title.TextXAlignment = Enum.TextXAlignment.Left
title.Parent = frame
Instance.new("UICorner", title).CornerRadius = UDim.new(0, 10)

local titleFix = Instance.new("Frame")
titleFix.Size = UDim2.new(1, 0, 0, 12)
titleFix.Position = UDim2.new(0, 0, 1, -12)
titleFix.BackgroundColor3 = Color3.fromRGB(26, 26, 34)
titleFix.BackgroundTransparency = 0.3; titleFix.BorderSizePixel = 0
titleFix.Parent = title

local function makeCoordRow(yPos, labelText, color)
    local row = Instance.new("Frame")
    row.Size = UDim2.new(1, -16, 0, 16)
    row.Position = UDim2.new(0, 8, 0, yPos)
    row.BackgroundTransparency = 1; row.Parent = frame
    local lbl = Instance.new("TextLabel")
    lbl.Size = UDim2.new(0, 20, 1, 0); lbl.Position = UDim2.new(0, 4, 0, 0)
    lbl.BackgroundTransparency = 1; lbl.Text = labelText
    lbl.TextColor3 = color; lbl.Font = Enum.Font.GothamBold
    lbl.TextSize = 11; lbl.TextXAlignment = Enum.TextXAlignment.Left
    lbl.Parent = row
    local val = Instance.new("TextLabel")
    val.Size = UDim2.new(1, -26, 1, 0); val.Position = UDim2.new(0, 26, 0, 0)
    val.BackgroundTransparency = 1; val.Text = "0.00"
    val.TextColor3 = Color3.fromRGB(240, 240, 255); val.Font = Enum.Font.Code
    val.TextSize = 11; val.TextXAlignment = Enum.TextXAlignment.Left
    val.Parent = row
    return val
end

local xLabel = makeCoordRow(30, "X", Color3.fromRGB(255, 90, 90))
local yLabel = makeCoordRow(46, "Y", Color3.fromRGB(90, 255, 130))
local zLabel = makeCoordRow(62, "Z", Color3.fromRGB(90, 150, 255))

local sep = Instance.new("Frame")
sep.Size = UDim2.new(1, -16, 0, 1)
sep.Position = UDim2.new(0, 8, 0, 82)
sep.BackgroundColor3 = Color3.fromRGB(70, 70, 95)
sep.BorderSizePixel = 0; sep.Parent = frame

local keyBtn = Instance.new("TextButton")
keyBtn.Size = UDim2.new(0, 70, 0, 26)
keyBtn.Position = UDim2.new(0, 8, 0, 88)
keyBtn.BackgroundColor3 = Color3.fromRGB(80, 80, 120)
keyBtn.BackgroundTransparency = 0.15; keyBtn.BorderSizePixel = 0
keyBtn.Text = "E"; keyBtn.TextColor3 = Color3.fromRGB(250, 250, 255)
keyBtn.Font = Enum.Font.GothamBold; keyBtn.TextSize = 11
keyBtn.AutoButtonColor = false; keyBtn.Parent = frame
Instance.new("UICorner", keyBtn).CornerRadius = UDim.new(0, 6)

local holdBtn = Instance.new("TextButton")
holdBtn.Size = UDim2.new(0, 70, 0, 26)
holdBtn.Position = UDim2.new(0, 82, 0, 88)
holdBtn.BackgroundColor3 = Color3.fromRGB(80, 80, 120)
holdBtn.BackgroundTransparency = 0.15; holdBtn.BorderSizePixel = 0
holdBtn.Text = "Hold: 50ms"; holdBtn.TextColor3 = Color3.fromRGB(250, 250, 255)
holdBtn.Font = Enum.Font.GothamBold; holdBtn.TextSize = 10
holdBtn.AutoButtonColor = false; holdBtn.Parent = frame
Instance.new("UICorner", holdBtn).CornerRadius = UDim.new(0, 6)

local textBox = Instance.new("TextBox")
textBox.Size = UDim2.new(0, W - 8 - 156 - 8, 0, 26)
textBox.Position = UDim2.new(0, 156, 0, 88)
textBox.BackgroundColor3 = Color3.fromRGB(28, 28, 40)
textBox.BackgroundTransparency = 0.1; textBox.BorderSizePixel = 0
textBox.Text = ""; textBox.PlaceholderText = "текст для ввода"
textBox.TextColor3 = Color3.fromRGB(240, 240, 255)
textBox.PlaceholderColor3 = Color3.fromRGB(120, 120, 140)
textBox.Font = Enum.Font.Code; textBox.TextSize = 11
textBox.ClearTextOnFocus = false; textBox.Parent = frame
Instance.new("UICorner", textBox).CornerRadius = UDim.new(0, 6)

local enterToggle = Instance.new("TextButton")
enterToggle.Size = UDim2.new(0, 78, 0, 22)
enterToggle.Position = UDim2.new(0, 8, 0, 120)
enterToggle.BackgroundColor3 = Color3.fromRGB(28, 28, 40)
enterToggle.BackgroundTransparency = 0.2; enterToggle.BorderSizePixel = 0
enterToggle.Text = "☑ Enter"; enterToggle.TextColor3 = Color3.fromRGB(50, 190, 100)
enterToggle.Font = Enum.Font.GothamBold; enterToggle.TextSize = 10
enterToggle.AutoButtonColor = false; enterToggle.Parent = frame
Instance.new("UICorner", enterToggle).CornerRadius = UDim.new(0, 5)

local pickMouseBtn = Instance.new("TextButton")
pickMouseBtn.Size = UDim2.new(0, 130, 0, 22)
pickMouseBtn.Position = UDim2.new(0, 90, 0, 120)
pickMouseBtn.BackgroundColor3 = Color3.fromRGB(0, 140, 200)
pickMouseBtn.BackgroundTransparency = 0.15; pickMouseBtn.BorderSizePixel = 0
pickMouseBtn.Text = "🎯 Pick (F4)"; pickMouseBtn.TextColor3 = Color3.fromRGB(250, 250, 255)
pickMouseBtn.Font = Enum.Font.GothamBold; pickMouseBtn.TextSize = 10
pickMouseBtn.AutoButtonColor = false; pickMouseBtn.Parent = frame
Instance.new("UICorner", pickMouseBtn).CornerRadius = UDim.new(0, 5)

local clickTypeBtn = Instance.new("TextButton")
clickTypeBtn.Size = UDim2.new(0, W - 8 - 224 - 8, 0, 22)
clickTypeBtn.Position = UDim2.new(0, 224, 0, 120)
clickTypeBtn.BackgroundColor3 = Color3.fromRGB(80, 80, 120)
clickTypeBtn.BackgroundTransparency = 0.15; clickTypeBtn.BorderSizePixel = 0
clickTypeBtn.Text = "Click: Left"; clickTypeBtn.TextColor3 = Color3.fromRGB(250, 250, 255)
clickTypeBtn.Font = Enum.Font.GothamBold; clickTypeBtn.TextSize = 10
clickTypeBtn.AutoButtonColor = false; clickTypeBtn.Parent = frame
Instance.new("UICorner", clickTypeBtn).CornerRadius = UDim.new(0, 5)

local mouseInfo = Instance.new("TextLabel")
mouseInfo.Size = UDim2.new(1, -76, 0, 18)
mouseInfo.Position = UDim2.new(0, 8, 0, 148)
mouseInfo.BackgroundTransparency = 1
mouseInfo.Text = "🎯 not picked"
mouseInfo.TextColor3 = Color3.fromRGB(120, 120, 140)
mouseInfo.Font = Enum.Font.Gotham; mouseInfo.TextSize = 10
mouseInfo.TextXAlignment = Enum.TextXAlignment.Left
mouseInfo.TextTruncate = Enum.TextTruncate.AtEnd
mouseInfo.Parent = frame

local clearMouseBtn = Instance.new("TextButton")
clearMouseBtn.Size = UDim2.new(0, 60, 0, 18)
clearMouseBtn.Position = UDim2.new(1, -68, 0, 148)
clearMouseBtn.BackgroundColor3 = Color3.fromRGB(145, 65, 65)
clearMouseBtn.BackgroundTransparency = 0.15
clearMouseBtn.BorderSizePixel = 0
clearMouseBtn.Text = "✕ clear"
clearMouseBtn.TextColor3 = Color3.fromRGB(250, 250, 255)
clearMouseBtn.Font = Enum.Font.GothamBold
clearMouseBtn.TextSize = 9
clearMouseBtn.AutoButtonColor = false
clearMouseBtn.Parent = frame
Instance.new("UICorner", clearMouseBtn).CornerRadius = UDim.new(0, 5)

local function updateMouseInfo()
    if not S.currentMouseScreen then
        mouseInfo.Text = "🎯 not picked · " .. S.currentClickType
        mouseInfo.TextColor3 = Color3.fromRGB(120, 120, 140)
    else
        local s = S.currentMouseScreen
        local tag = S.currentMouseIsUI and " [UI]" or (S.currentMouseWorld and " [3D]" or "")
        mouseInfo.Text = string.format("🎯(%d,%d)%s · %s",
            math.floor(s.X), math.floor(s.Y), tag, S.currentClickType)
        mouseInfo.TextColor3 = Color3.fromRGB(255, 175, 65)
    end
end

local function makeBtn(xPos, yPos, w, h, text, color, onClick)
    local btn = Instance.new("TextButton")
    btn.Size = UDim2.new(0, w, 0, h)
    btn.Position = UDim2.new(0, xPos, 0, yPos)
    btn.BackgroundColor3 = color; btn.BackgroundTransparency = 0.1
    btn.BorderSizePixel = 0; btn.Text = text
    btn.TextColor3 = Color3.fromRGB(250, 250, 255)
    btn.Font = Enum.Font.GothamBold; btn.TextSize = 10
    btn.AutoButtonColor = false; btn.Parent = frame
    Instance.new("UICorner", btn).CornerRadius = UDim.new(0, 6)
    local base = color
    btn.MouseEnter:Connect(function()
        btn.BackgroundColor3 = base:Lerp(Color3.new(1,1,1), 0.2)
    end)
    btn.MouseLeave:Connect(function() btn.BackgroundColor3 = base end)
    if onClick then btn.MouseButton1Click:Connect(onClick) end
    return btn
end

local loopBtn = makeBtn(8, 172, (W - 16)/2 - 2, 26, "☐ AutoLoop (re-tour on join)",
    Color3.fromRGB(60, 90, 130), function()
        textBox:ReleaseFocus()
        S.autoLoop = not S.autoLoop
        loopBtn.Text = (S.autoLoop and "☑" or "☐") .. " AutoLoop (re-tour on join)"
        loopBtn.BackgroundColor3 = S.autoLoop and Color3.fromRGB(50, 190, 100) or Color3.fromRGB(60, 90, 130)
        saveState()
    end)

local hopBtn = makeBtn((W - 16)/2 + 10, 172, (W - 16)/2 - 2, 26, "☐ Hop after tour",
    Color3.fromRGB(60, 90, 130), function()
        textBox:ReleaseFocus()
        S.hopAfterTour = not S.hopAfterTour
        hopBtn.Text = (S.hopAfterTour and "☑" or "☐") .. " Hop after tour"
        hopBtn.BackgroundColor3 = S.hopAfterTour and Color3.fromRGB(50, 190, 100) or Color3.fromRGB(60, 90, 130)
        saveState()
    end)

local btnY = 204
local btnW = (W - 48) / 5
local coordsBtn = makeBtn(8,            btnY, btnW, 30, "📍 COORDS", Color3.fromRGB(200, 160, 50))
local addBtn    = makeBtn(16 + btnW,    btnY, btnW, 30, "＋ ADD",   Color3.fromRGB(50, 190, 100))
local tourBtn   = makeBtn(24 + btnW*2,  btnY, btnW, 30, "▶ TOUR",  Color3.fromRGB(0, 140, 200))
local stopBtn   = makeBtn(32 + btnW*3,  btnY, btnW, 30, "⏹ STOP",  Color3.fromRGB(145, 65, 65))
local clearBtn  = makeBtn(40 + btnW*4,  btnY, btnW, 30, "🗑 CLEAR", Color3.fromRGB(110, 45, 110))

local status = Instance.new("TextLabel")
status.Size = UDim2.new(1, -16, 0, 16)
status.Position = UDim2.new(0, 8, 0, 240)
status.BackgroundTransparency = 1
status.Text = "готов"
status.TextColor3 = Color3.fromRGB(175, 175, 195)
status.Font = Enum.Font.Gotham; status.TextSize = 10
status.TextXAlignment = Enum.TextXAlignment.Left
status.Parent = frame

local function setStatus(t, col)
    status.Text = t or ""
    status.TextColor3 = col or Color3.fromRGB(175, 175, 195)
end

local saveInfo = Instance.new("TextLabel")
saveInfo.Size = UDim2.new(1, -16, 0, 14)
saveInfo.Position = UDim2.new(0, 8, 0, 258)
saveInfo.BackgroundTransparency = 1
saveInfo.Text = "💾 save unavailable"
saveInfo.TextColor3 = Color3.fromRGB(120, 120, 140)
saveInfo.Font = Enum.Font.Gotham; saveInfo.TextSize = 9
saveInfo.TextXAlignment = Enum.TextXAlignment.Left
saveInfo.Parent = frame

local function updateSaveInfo(extraText)
    if canSave() then
        saveInfo.Text = "💾 auto-save: " .. STATE_FILE
            .. (extraText and ("  ·  " .. extraText) or "")
        saveInfo.TextColor3 = Color3.fromRGB(50, 190, 100)
    else
        saveInfo.Text = "⚠ save unavailable"
        saveInfo.TextColor3 = Color3.fromRGB(255, 175, 65)
    end
end

local scrollList = Instance.new("ScrollingFrame")
scrollList.Size = UDim2.new(1, -16, 1, -276)
scrollList.Position = UDim2.new(0, 8, 0, 278)
scrollList.BackgroundColor3 = Color3.fromRGB(24, 24, 32)
scrollList.BackgroundTransparency = 0.3; scrollList.BorderSizePixel = 0
scrollList.ScrollBarThickness = 5
scrollList.ScrollBarImageColor3 = Color3.fromRGB(0, 195, 255)
scrollList.AutomaticCanvasSize = Enum.AutomaticSize.Y
scrollList.CanvasSize = UDim2.new(0, 0, 0, 0)
scrollList.Parent = frame
Instance.new("UICorner", scrollList).CornerRadius = UDim.new(0, 6)

local listLayout = Instance.new("UIListLayout")
listLayout.Padding = UDim.new(0, 3)
listLayout.SortOrder = Enum.SortOrder.LayoutOrder
listLayout.Parent = scrollList

local listPad = Instance.new("UIPadding")
listPad.PaddingLeft = UDim.new(0, 4); listPad.PaddingRight = UDim.new(0, 4)
listPad.PaddingTop = UDim.new(0, 4); listPad.PaddingBottom = UDim.new(0, 4)
listPad.Parent = scrollList

--=====================================================================
-- LIST RENDER
--=====================================================================
local function renderList()
    for _, c in ipairs(scrollList:GetChildren()) do
        if c:IsA("Frame") then c:Destroy() end
    end
    for i, pt in ipairs(S.points) do
        local row = Instance.new("Frame")
        row.Size = UDim2.new(1, 0, 0, 56)
        row.LayoutOrder = i
        row.BackgroundColor3 = Color3.fromRGB(28, 28, 40)
        row.BackgroundTransparency = 0.35; row.BorderSizePixel = 0
        row.Parent = scrollList
        Instance.new("UICorner", row).CornerRadius = UDim.new(0, 4)

        local upBtn = Instance.new("TextButton")
        upBtn.Size = UDim2.new(0, 16, 0, 16)
        upBtn.Position = UDim2.new(0, 2, 0.5, -20)
        upBtn.BackgroundColor3 = (i > 1) and Color3.fromRGB(60, 110, 160) or Color3.fromRGB(42, 42, 52)
        upBtn.BackgroundTransparency = 0.1
        upBtn.BorderSizePixel = 0
        upBtn.Text = "▲"
        upBtn.TextColor3 = (i > 1) and Color3.fromRGB(250, 250, 255) or Color3.fromRGB(85, 85, 105)
        upBtn.Font = Enum.Font.GothamBold
        upBtn.TextSize = 10
        upBtn.AutoButtonColor = false
        upBtn.Parent = row
        Instance.new("UICorner", upBtn).CornerRadius = UDim.new(0, 3)
        if i > 1 then
            upBtn.MouseButton1Click:Connect(function()
                if not S.points[i] or not S.points[i-1] then return end
                S.points[i], S.points[i-1] = S.points[i-1], S.points[i]
                renderList(); saveState()
                updateSaveInfo("moved #" .. i .. " → #" .. (i-1))
                setStatus(string.format("↕ #%d ↔ #%d", i, i-1), Color3.fromRGB(0, 195, 255))
            end)
        end

        local downBtn = Instance.new("TextButton")
        downBtn.Size = UDim2.new(0, 16, 0, 16)
        downBtn.Position = UDim2.new(0, 2, 0.5, 4)
        downBtn.BackgroundColor3 = (i < #S.points) and Color3.fromRGB(60, 110, 160) or Color3.fromRGB(42, 42, 52)
        downBtn.BackgroundTransparency = 0.1
        downBtn.BorderSizePixel = 0
        downBtn.Text = "▼"
        downBtn.TextColor3 = (i < #S.points) and Color3.fromRGB(250, 250, 255) or Color3.fromRGB(85, 85, 105)
        downBtn.Font = Enum.Font.GothamBold
        downBtn.TextSize = 10
        downBtn.AutoButtonColor = false
        downBtn.Parent = row
        Instance.new("UICorner", downBtn).CornerRadius = UDim.new(0, 3)
        if i < #S.points then
            downBtn.MouseButton1Click:Connect(function()
                if not S.points[i] or not S.points[i+1] then return end
                S.points[i], S.points[i+1] = S.points[i+1], S.points[i]
                renderList(); saveState()
                updateSaveInfo("moved #" .. i .. " → #" .. (i+1))
                setStatus(string.format("↕ #%d ↔ #%d", i, i+1), Color3.fromRGB(0, 195, 255))
            end)
        end

        local idx = Instance.new("TextLabel")
        idx.Size = UDim2.new(0, 22, 0, 20)
        idx.Position = UDim2.new(0, 20, 0.5, -10)
        idx.BackgroundTransparency = 1; idx.Text = "#" .. i
        idx.TextColor3 = Color3.fromRGB(0, 195, 255)
        idx.Font = Enum.Font.GothamBold; idx.TextSize = 11
        idx.TextXAlignment = Enum.TextXAlignment.Left; idx.Parent = row

        local coordsLbl = Instance.new("TextLabel")
        coordsLbl.Size = UDim2.new(1, -154, 0, 16)
        coordsLbl.Position = UDim2.new(0, 44, 0, 2)
        coordsLbl.BackgroundTransparency = 1
        coordsLbl.Text = string.format("%.1f, %.1f, %.1f", pt.pos.X, pt.pos.Y, pt.pos.Z)
        coordsLbl.TextColor3 = Color3.fromRGB(240, 240, 255); coordsLbl.Font = Enum.Font.Code
        coordsLbl.TextSize = 10; coordsLbl.TextXAlignment = Enum.TextXAlignment.Left
        coordsLbl.TextTruncate = Enum.TextTruncate.AtEnd; coordsLbl.Parent = row

        local hold = pt.keyHold or 0.05
        local holdStr = (hold >= 1) and string.format("%.0fs", hold)
            or (hold >= 0.1) and string.format("%.1fs", hold)
            or string.format("%dms", math.floor(hold * 1000))

        local parts = {}
        if pt.key then table.insert(parts, "⚡" .. pt.key.Name .. "(" .. holdStr .. ")") end
        if (pt.mouseScreen or pt.mouseWorld) and pt.clickType ~= "none" then
            table.insert(parts, pt.mouseIsUI and "🎯UI" or "🎯")
        end
        if pt.text and #pt.text > 0 then
            table.insert(parts, '"' .. pt.text .. '"' .. (pt.enter and "↵" or ""))
        end
        if #parts == 0 then parts = { "📍 coords only" } end

        local actionLbl = Instance.new("TextLabel")
        actionLbl.Size = UDim2.new(1, -154, 0, 14)
        actionLbl.Position = UDim2.new(0, 44, 0, 20)
        actionLbl.BackgroundTransparency = 1
        actionLbl.Text = table.concat(parts, "·")
        actionLbl.TextColor3 = (#parts == 1 and parts[1] == "📍 coords only")
            and Color3.fromRGB(200, 160, 50) or Color3.fromRGB(255, 175, 65)
        actionLbl.Font = Enum.Font.Code; actionLbl.TextSize = 9
        actionLbl.TextXAlignment = Enum.TextXAlignment.Left
        actionLbl.TextTruncate = Enum.TextTruncate.AtEnd; actionLbl.Parent = row

        local mouseStr
        if pt.mouseScreen then
            mouseStr = string.format("🎯(%d,%d)%s %s",
                math.floor(pt.mouseScreen.X), math.floor(pt.mouseScreen.Y),
                pt.mouseIsUI and "UI" or "3D",
                pt.clickType == "left" and "L"
                    or pt.clickType == "right" and "R"
                    or pt.clickType == "double" and "D" or "N")
        else
            mouseStr = "🎯 none"
        end
        local mouseLbl = Instance.new("TextLabel")
        mouseLbl.Size = UDim2.new(1, -154, 0, 14)
        mouseLbl.Position = UDim2.new(0, 44, 0, 36)
        mouseLbl.BackgroundTransparency = 1; mouseLbl.Text = mouseStr
        mouseLbl.TextColor3 = pt.mouseScreen and Color3.fromRGB(140, 220, 255) or Color3.fromRGB(90, 90, 110)
        mouseLbl.Font = Enum.Font.Code; mouseLbl.TextSize = 9
        mouseLbl.TextXAlignment = Enum.TextXAlignment.Left
        mouseLbl.TextTruncate = Enum.TextTruncate.AtEnd; mouseLbl.Parent = row

        if pt.mouseScreen or pt.mouseWorld then
            local removeMouseBtn = Instance.new("TextButton")
            removeMouseBtn.Size = UDim2.new(0, 24, 0, 24)
            removeMouseBtn.Position = UDim2.new(1, -98, 0.5, -12)
            removeMouseBtn.BackgroundColor3 = Color3.fromRGB(255, 140, 40)
            removeMouseBtn.BackgroundTransparency = 0.1
            removeMouseBtn.BorderSizePixel = 0
            removeMouseBtn.Text = "✕"
            removeMouseBtn.TextColor3 = Color3.fromRGB(255, 255, 255)
            removeMouseBtn.Font = Enum.Font.GothamBold
            removeMouseBtn.TextSize = 11
            removeMouseBtn.AutoButtonColor = false
            removeMouseBtn.Parent = row
            Instance.new("UICorner", removeMouseBtn).CornerRadius = UDim.new(0, 4)

            removeMouseBtn.MouseButton1Click:Connect(function()
                if not S.points[i] then return end
                S.points[i].mouseScreen = nil
                S.points[i].mouseWorld = nil
                S.points[i].mouseIsUI = false
                S.points[i].clickType = "none"
                renderList()
                saveState()
                updateSaveInfo("mouse removed #" .. i)
                setStatus(string.format("✕ mouse removed from #%d", i), Color3.fromRGB(255, 140, 40))
            end)
        end

        local goBtn = Instance.new("TextButton")
        goBtn.Size = UDim2.new(0, 40, 0, 24)
        goBtn.Position = UDim2.new(1, -70, 0.5, -12)
        goBtn.BackgroundColor3 = Color3.fromRGB(0, 140, 200)
        goBtn.BackgroundTransparency = 0.1; goBtn.BorderSizePixel = 0
        goBtn.Text = "GO"; goBtn.TextColor3 = Color3.fromRGB(255, 255, 255)
        goBtn.Font = Enum.Font.GothamBold; goBtn.TextSize = 10
        goBtn.AutoButtonColor = false; goBtn.Parent = row
        Instance.new("UICorner", goBtn).CornerRadius = UDim.new(0, 4)

        local delBtn = Instance.new("TextButton")
        delBtn.Size = UDim2.new(0, 24, 0, 24)
        delBtn.Position = UDim2.new(1, -26, 0.5, -12)
        delBtn.BackgroundColor3 = Color3.fromRGB(145, 65, 65)
        delBtn.BackgroundTransparency = 0.1; delBtn.BorderSizePixel = 0
        delBtn.Text = "X"; delBtn.TextColor3 = Color3.fromRGB(255, 255, 255)
        delBtn.Font = Enum.Font.GothamBold; delBtn.TextSize = 11
        delBtn.AutoButtonColor = false; delBtn.Parent = row
        Instance.new("UICorner", delBtn).CornerRadius = UDim.new(0, 4)

        goBtn.MouseButton1Click:Connect(function()
            if S.tourActive then S.tourActive = false end
            if not S.points[i] then return end
            local ptCopy = S.points[i]
            textBox:ReleaseFocus()
            setStatus(string.format("→ #%d", i))
            startFly(ptCopy.pos, ptCopy.cf, function()
                setStatus(string.format("✓ #%d — выполняю", i))
                local cur = getRoot()
                local hover = nil
                if cur then
                    applyArrivalView(ptCopy, cur)
                    hover = Instance.new("BodyVelocity")
                    hover.Name = "CoordHUD_Hover"
                    hover.MaxForce = Vector3.new(1e6, 1e6, 1e6)
                    hover.Velocity = Vector3.zero; hover.Parent = cur
                end
                task.spawn(function()
                    task.wait(0.05)
                    executeAction(ptCopy)
                    task.wait(S.tourDelay)
                    if hover and hover.Parent then pcall(function() hover:Destroy() end) end
                    restoreArrivalCamera()
                    setStatus(string.format("✓ #%d готово", i), Color3.fromRGB(50, 190, 100))
                end)
            end)
        end)

        delBtn.MouseButton1Click:Connect(function()
            if S.tourActive then S.tourActive = false; stopFly()
                setStatus("⏹ тур остановлен") end
            table.remove(S.points, i)
            renderList()
            saveState()
            updateSaveInfo("deleted #" .. i)
            setStatus(string.format("удалено · всего: %d", #S.points))
        end)
    end
end

--=====================================================================
-- TOUR
--=====================================================================
local function stopTour()
    S.tourActive = false
    S.tourIndex = 1
    stopFly()
    restoreArrivalCamera()
end

local function onTourSuccess()
    local n = #S.points
    setStatus(string.format("✓ тур завершён (%d точек)", n), Color3.fromRGB(50, 190, 100))
    if S.hopAfterTour then
        task.wait(0.5)
        saveState()

        local hasFile = type(isfile) == "function" and isfile(SCRIPT_FILE)
        local hasQueue = (syn and type(syn.queue_on_teleport) == "function")
            or type(queue_on_teleport) == "function"
            or type(queueteleport) == "function"
        if not hasFile or not hasQueue then
            dprint("hop warnings: hasFile=" .. tostring(hasFile) .. " hasQueue=" .. tostring(hasQueue))
            setStatus("⚠ auto-rejoin unavailable — хоп без возврата", Color3.fromRGB(255, 175, 65))
            task.wait(0.6)
        end

        queueAutoRejoin()
        task.wait(0.3)
        setStatus("⏳ сервер хоп...", Color3.fromRGB(255, 175, 65))
        local ok = serverHop()
        if not ok then
            setStatus("✗ хоп не удался — нажми TOUR чтобы повторить", Color3.fromRGB(225, 75, 75))
        end
    end
end

local goNext
goNext = function()
    if not S.tourActive then return end
    if S.tourIndex > #S.points then
        S.tourActive = false
        stopFly()
        restoreArrivalCamera()
        onTourSuccess()
        return
    end
    local pt = S.points[S.tourIndex]
    setStatus(string.format("→ #%d / %d", S.tourIndex, #S.points))
    local ok = startFly(pt.pos, pt.cf, function()
        setStatus(string.format("✓ #%d — выполняю", S.tourIndex))
        local cur = getRoot()
        local hover = nil
        if cur then
            applyArrivalView(pt, cur)
            hover = Instance.new("BodyVelocity")
            hover.Name = "CoordHUD_Hover"
            hover.MaxForce = Vector3.new(1e6, 1e6, 1e6)
            hover.Velocity = Vector3.zero; hover.Parent = cur
        end
        task.spawn(function()
            task.wait(0.05)
            executeAction(pt)
            task.wait(S.tourDelay)
            if hover and hover.Parent then pcall(function() hover:Destroy() end) end
            restoreArrivalCamera()
            if S.tourActive then
                S.tourIndex = S.tourIndex + 1
                goNext()
            end
        end)
    end)
    if not ok then
        S.tourActive = false
        setStatus("✗ нет персонажа", Color3.fromRGB(225, 75, 75))
    end
end

local function startTour()
    if #S.points == 0 then
        setStatus("✗ нет точек", Color3.fromRGB(225, 75, 75)); return
    end
    if S.tourActive then
        setStatus("уже идёт", Color3.fromRGB(255, 175, 65)); return
    end
    S.tourActive = true
    S.tourIndex = 1
    goNext()
end

local function tryAutoStart()
    if S.autoTourStarted then return end
    if not S.autoLoop then return end
    if #S.points == 0 then return end
    S.autoTourStarted = true
    task.spawn(function()
        for _ = 1, 40 do
            task.wait(0.5)
            if getRoot() then break end
        end
        if not getRoot() then
            setStatus("✗ авто-старт: нет персонажа", Color3.fromRGB(225, 75, 75))
            S.autoTourStarted = false
            return
        end
        setStatus("авто-старт тура...", Color3.fromRGB(0, 195, 255))
        task.wait(0.3)
        startTour()
    end)
end

--=====================================================================
-- WIRE BUTTONS
--=====================================================================
enterToggle.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    S.currentEnter = not S.currentEnter
    enterToggle.Text = (S.currentEnter and "☑" or "☐") .. " Enter"
    enterToggle.TextColor3 = S.currentEnter and Color3.fromRGB(50, 190, 100) or Color3.fromRGB(175, 175, 195)
    saveState()
end)

local CLICK_CYCLE = { "left", "right", "double", "none" }
local CLICK_LABEL = { left = "Click: Left", right = "Click: Right", double = "Click: Double", none = "Click: None" }
clickTypeBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    local i = 1
    for idx, t in ipairs(CLICK_CYCLE) do
        if t == S.currentClickType then i = idx break end
    end
    i = (i % #CLICK_CYCLE) + 1
    S.currentClickType = CLICK_CYCLE[i]
    clickTypeBtn.Text = CLICK_LABEL[S.currentClickType]
    updateMouseInfo()
    saveState()
end)

holdBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    S.currentKeyHoldIdx = (S.currentKeyHoldIdx % #HOLD_CYCLE) + 1
    S.currentKeyHold = HOLD_CYCLE[S.currentKeyHoldIdx]
    holdBtn.Text = "Hold: " .. HOLD_LABEL[S.currentKeyHoldIdx]
    saveState()
end)

pickMouseBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    S.pickArmMode = true
    pickMouseBtn.Text = "click..."
    pickMouseBtn.BackgroundColor3 = Color3.fromRGB(255, 175, 65)
    setStatus("кликни по миру/полю чтобы запомнить точку", Color3.fromRGB(255, 175, 65))
end)

clearMouseBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    if not S.currentMouseScreen and not S.currentMouseWorld then
        setStatus("🎯 и так пусто", Color3.fromRGB(120, 120, 140))
        return
    end
    S.currentMouseScreen = nil
    S.currentMouseWorld = nil
    S.currentMouseIsUI = false
    updateMouseInfo()
    setStatus("🎯 mouse cleared", Color3.fromRGB(255, 140, 40))
end)

coordsBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    local hrp = getRoot()
    if not hrp then
        setStatus("✗ нет персонажа", Color3.fromRGB(225, 75, 75)); return
    end
    local cam = workspace.CurrentCamera
    table.insert(S.points, {
        pos = hrp.Position, cf = hrp.CFrame,
        camCF = cam and cam.CFrame or nil,
        fov = cam and cam.FieldOfView or nil,
        key = nil, keyHold = 0,
        text = "", enter = false,
        mouseScreen = nil, mouseWorld = nil, mouseIsUI = false,
        clickType = "none",
    })
    renderList()
    saveState()
    updateSaveInfo("+" .. #S.points)
    setStatus(string.format("📍 координата #%d (без действий)", #S.points), Color3.fromRGB(50, 190, 100))
end)

addBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    local hrp = getRoot()
    if not hrp then
        setStatus("✗ нет персонажа", Color3.fromRGB(225, 75, 75)); return
    end
    local cam = workspace.CurrentCamera
    table.insert(S.points, {
        pos = hrp.Position, cf = hrp.CFrame,
        camCF = cam and cam.CFrame or nil,
        fov = cam and cam.FieldOfView or nil,
        key = S.currentKey, keyHold = S.currentKeyHold,
        text = textBox.Text, enter = S.currentEnter,
        mouseScreen = S.currentMouseScreen,
        mouseWorld = S.currentMouseWorld,
        mouseIsUI = S.currentMouseIsUI,
        clickType = S.currentClickType,
    })
    renderList()
    saveState()
    updateSaveInfo("+" .. #S.points)
    setStatus(string.format("＋ добавлено #%d", #S.points), Color3.fromRGB(50, 190, 100))
end)

tourBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    startTour()
end)

stopBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    if S.tourActive then
        stopTour()
        setStatus("⏹ тур остановлен", Color3.fromRGB(255, 175, 65))
    elseif S.flyActive then
        stopFly()
        restoreArrivalCamera()
        setStatus("⏹ полёт остановлен", Color3.fromRGB(255, 175, 65))
    end
end)

clearBtn.MouseButton1Click:Connect(function()
    if #S.points == 0 then setStatus("уже пусто"); return end
    stopTour()
    S.points = {}
    renderList()
    saveState()
    updateSaveInfo("cleared")
    setStatus("очищено")
end)

keyBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    S.rebindMode = true
    keyBtn.Text = "..."
    keyBtn.BackgroundColor3 = Color3.fromRGB(255, 175, 65)
    setStatus("нажми клавишу (Esc=отмена, Backspace=без клавиши)", Color3.fromRGB(255, 175, 65))
end)
keyBtn.MouseEnter:Connect(function()
    if not S.rebindMode then keyBtn.BackgroundColor3 = Color3.fromRGB(110, 110, 160) end
end)
keyBtn.MouseLeave:Connect(function()
    if not S.rebindMode then keyBtn.BackgroundColor3 = Color3.fromRGB(80, 80, 120) end
end)

local function finishRebind(keyCode)
    S.rebindMode = false
    if keyCode then S.currentKey = keyCode; keyBtn.Text = keyCode.Name
    else S.currentKey = nil; keyBtn.Text = "NONE" end
    keyBtn.BackgroundColor3 = Color3.fromRGB(80, 80, 120)
    saveState()
    setStatus("готов")
end

textBox.Focused:Connect(function()
    if S.rebindMode then finishRebind(S.currentKey or Enum.KeyCode.E) end
end)

--=====================================================================
-- DRAG
--=====================================================================
local dragging, dragStart, startPos = false, nil, nil
title.InputBegan:Connect(function(input)
    if input.UserInputType == Enum.UserInputType.MouseButton1
       or input.UserInputType == Enum.UserInputType.Touch then
        dragging = true; dragStart = input.Position; startPos = frame.Position
    end
end)
UserInputService.InputChanged:Connect(function(input)
    if dragging and (input.UserInputType == Enum.UserInputType.MouseMovement
       or input.UserInputType == Enum.UserInputType.Touch) then
        local delta = input.Position - dragStart
        frame.Position = UDim2.new(
            startPos.X.Scale, startPos.X.Offset + delta.X,
            startPos.Y.Scale, startPos.Y.Offset + delta.Y)
    end
end)
UserInputService.InputEnded:Connect(function(input)
    if input.UserInputType == Enum.UserInputType.MouseButton1
       or input.UserInputType == Enum.UserInputType.Touch then
        dragging = false
    end
end)

--=====================================================================
-- INPUT
--=====================================================================
local function doPickMouse()
    local vp, w, isUI = captureMouseAtCursor()
    S.currentMouseScreen = vp
    S.currentMouseWorld = w
    S.currentMouseIsUI = isUI
    updateMouseInfo()
    pickMouseBtn.Text = "🎯 Pick (F4)"
    pickMouseBtn.BackgroundColor3 = Color3.fromRGB(0, 140, 200)
    S.pickArmMode = false
    setStatus(string.format("🎯 (%d,%d) %s", math.floor(vp.X), math.floor(vp.Y), isUI and "[UI]" or "[3D]"), Color3.fromRGB(50, 190, 100))
    dprint("picked mouse vp=", vp.X, vp.Y, "isUI=", isUI)
end

UserInputService.InputBegan:Connect(function(input, gp)
    if gp then return end
    if S.rebindMode and input.UserInputType == Enum.UserInputType.Keyboard then
        if input.KeyCode == Enum.KeyCode.Escape then finishRebind(S.currentKey or Enum.KeyCode.E)
        elseif input.KeyCode == Enum.KeyCode.Backspace then finishRebind(nil)
        else finishRebind(input.KeyCode) end
        return
    end
    if S.pickArmMode and input.UserInputType == Enum.UserInputType.MouseButton1 then
        doPickMouse(); return
    end
    if input.UserInputType == Enum.UserInputType.Keyboard then
        if input.KeyCode == Enum.KeyCode.F4 then doPickMouse(); return end
        if input.KeyCode == Enum.KeyCode.F2 then
            if gui then gui.Enabled = not gui.Enabled end
            return
        end
    end
end)

--=====================================================================
-- MAIN LOOP
--=====================================================================
RunService.RenderStepped:Connect(function(dt)
    local hrp = getRoot()
    if hrp then
        local p = hrp.Position
        xLabel.Text = string.format("%.2f", p.X)
        yLabel.Text = string.format("%.2f", p.Y)
        zLabel.Text = string.format("%.2f", p.Z)
    else
        xLabel.Text = "—"; yLabel.Text = "—"; zLabel.Text = "—"
    end
    if S.flyActive then
        local cur = getRoot()
        if not cur or not S.bv or not S.bv.Parent then
            local cb = S.flyOnArrive; stopFly(); if cb then cb() end; return
        end
        local diff = S.flyTarget - cur.Position
        local dist = diff.Magnitude
        if dist < S.arrivalDist then
            local cb = S.flyOnArrive; stopFly(); if cb then cb() end; return
        end
        local speed
        if dist < 6 then
            speed = math.min(dist * 6, S.maxSpeed)
        else
            speed = math.min(dist * 16, S.maxSpeed)
        end
        S.bv.Velocity = diff.Unit * speed
    end
end)

--=====================================================================
-- RESPAWN
--=====================================================================
player.CharacterAdded:Connect(function()
    if S.tourActive then
        stopTour()
        setStatus("⏹ респавн — тур остановлен", Color3.fromRGB(255, 175, 65))
    end
    stopFly()
    restoreArrivalCamera()
    tryAutoStart()
end)

--=====================================================================
-- INIT
--=====================================================================
if loadState() then
    renderList()
    if S.currentKey then keyBtn.Text = S.currentKey.Name end
    for i, h in ipairs(HOLD_CYCLE) do
        if math.abs(h - S.currentKeyHold) < 0.001 then
            S.currentKeyHoldIdx = i
            holdBtn.Text = "Hold: " .. HOLD_LABEL[i]
            break
        end
    end
    enterToggle.Text = (S.currentEnter and "☑" or "☐") .. " Enter"
    enterToggle.TextColor3 = S.currentEnter and Color3.fromRGB(50, 190, 100) or Color3.fromRGB(175, 175, 195)
    clickTypeBtn.Text = CLICK_LABEL[S.currentClickType] or "Click: Left"
    loopBtn.Text = (S.autoLoop and "☑" or "☐") .. " AutoLoop (re-tour on join)"
    loopBtn.BackgroundColor3 = S.autoLoop and Color3.fromRGB(50, 190, 100) or Color3.fromRGB(60, 90, 130)
    hopBtn.Text = (S.hopAfterTour and "☑" or "☐") .. " Hop after tour"
    hopBtn.BackgroundColor3 = S.hopAfterTour and Color3.fromRGB(50, 190, 100) or Color3.fromRGB(60, 90, 130)
    updateSaveInfo("loaded " .. #S.points .. " pts")
    setStatus("готов · загружено " .. #S.points .. " точек", Color3.fromRGB(50, 190, 100))
else
    renderList()
    updateSaveInfo("new session")
    setStatus("готов · COORDS · ADD · TOUR · F4 pick")
end
updateMouseInfo()
tryAutoStart()

print("[CoordHUD] PATCH v3.6: server hop MIN_PLAYERS + сортировка по убыванию")
