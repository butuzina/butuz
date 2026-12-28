--=====================================================================
-- Multi-Waypoint HUD + Save + Auto-Loop + Server Hop
-- PATCH v4.2.5: server hop фильтр регионов (DE/NL/FR), 50 попыток
--               + AUTO-LOAD конфига
--               + HANG кнопка = режим для новых точек
--               + per-point ❄ = зависнуть после прибытия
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

local STATE_FILE    = "coordhud_state.json"
local SCRIPT_FILE   = "coordhud_script.lua"
local CONFIG_PREFIX = "coordhud_cfg_"

local gui

local HOLD_CYCLE = { 0.05, 0.15, 0.3, 0.5, 1.0, 2.0, 5.0 }
local HOLD_LABEL = { "50ms", "150ms", "0.3s", "0.5s", "1s", "2s", "5s" }
local CLICK_CYCLE = { "left", "right", "double", "none" }
local CLICK_LABEL = {
    left   = "Click: Left",
    right  = "Click: Right",
    double = "Click: Double",
    none   = "Click: None",
}

local PREFERRED_REGIONS_DEFAULT = { "DE", "NL", "FR" }
local STRICT_REGION_HOP_DEFAULT = true
local REGION_API                = "https://apis.rovalra.com/v1/servers/details"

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
    activeConfig = nil,
    autoLoad = true,
    hangOnArrive = false,   -- глобальный тоггл: применяется к НОВЫМ точкам
    preferredRegions = { "DE", "NL", "FR" },
    strictRegionHop  = STRICT_REGION_HOP_DEFAULT,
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
    if best then return best, "nearest" end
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
        task.wait(0.02)
        pcall(function() tb:ReleaseFocus() end)
        return true, "direct"
    end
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
        pcall(function() tb:ReleaseFocus() end)
        return true, "append"
    end
    pcall(function() tb:CaptureFocus() end)
    task.wait(0.05)
    typeString(value)
    task.wait(0.1)
    pcall(function() actual = tb.Text end)
    pcall(function() tb:ReleaseFocus() end)
    return actual == value, "vim"
end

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
    if math.abs(m.X - x) <= 4 and math.abs(m.Y - y) <= 4 then return true end
    local inset = getGuiInset()
    pcall(function() mousemoveabs(x + inset.X, y + inset.Y) end)
    task.wait(0.03)
    local m2 = player:GetMouse()
    if math.abs(m2.X - x) <= 4 and math.abs(m2.Y - y) <= 4 then return true end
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
    if not pos then return nil end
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
    tryMoveCursor(x, y)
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
        end
    end
    if not targetTextBox then
        task.wait(0.03)
        targetTextBox = getFocusedTextBox()
    end
    task.wait(0.05)
    return targetTextBox
end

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

local function executeAction(pt)
    if pt.key then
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
        if not tb then
            local deadline = os.clock() + 1.0
            while os.clock() < deadline and not tb do
                task.wait(0.06)
                tb = findAnyTextBox(absX, absY)
            end
        end
        if tb then
            setTextBoxValue(tb, pt.text)
        else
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

local function canSave()
    return type(writefile) == "function" and type(isfile) == "function" and type(readfile) == "function"
end

local function buildStateTable()
    local data = {
        autoLoop = S.autoLoop,
        hopAfterTour = S.hopAfterTour,
        activeConfig = S.activeConfig,
        autoLoad = S.autoLoad,
        hangOnArrive = S.hangOnArrive,
        preferredRegions = S.preferredRegions,
        strictRegionHop = S.strictRegionHop,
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
            hangOnArrive = pt.hangOnArrive == true,
        })
    end
    return data
end

local function applyStateTable(data)
    if type(data) ~= "table" then return false end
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
                    hangOnArrive = p.hangOnArrive == true,
                })
            end
        end
    end
    S.autoLoop = data.autoLoop == true
    S.hopAfterTour = data.hopAfterTour == true
    if type(data.activeConfig) == "string" and canSave() then
        local cfgFile = CONFIG_PREFIX .. (data.activeConfig:gsub("[^%w_%-]", "")) .. ".json"
        if isfile(cfgFile) then
            S.activeConfig = data.activeConfig
        else
            S.activeConfig = nil
        end
    else
        S.activeConfig = nil
    end
    if data.autoLoad ~= nil then S.autoLoad = data.autoLoad ~= false end
    if data.hangOnArrive ~= nil then S.hangOnArrive = data.hangOnArrive == true end
    if type(data.preferredRegions) == "table" then
        local regs = {}
        for _, r in ipairs(data.preferredRegions) do
            if type(r) == "string" then table.insert(regs, r:upper()) end
        end
        if #regs > 0 then S.preferredRegions = regs end
    end
    if data.strictRegionHop ~= nil then S.strictRegionHop = data.strictRegionHop == true end
    if type(data.currentKeyName) == "string" then
        local kc = Enum.KeyCode[data.currentKeyName]
        if kc then S.currentKey = kc end
    end
    if type(data.currentKeyHold) == "number" then S.currentKeyHold = data.currentKeyHold end
    if data.currentEnter ~= nil then S.currentEnter = data.currentEnter == true end
    if type(data.currentClickType) == "string" then S.currentClickType = data.currentClickType end
    return true
end

local function saveStateToFile(filename)
    if not canSave() then return false end
    local ok, encoded = pcall(function() return HttpService:JSONEncode(buildStateTable()) end)
    if not ok or not encoded then return false end
    local okW = pcall(writefile, filename, encoded)
    return okW, encoded
end

local function loadStateFromFile(filename)
    if not canSave() then return false end
    if not isfile(filename) then return false end
    local ok, raw = pcall(readfile, filename)
    if not ok or type(raw) ~= "string" or #raw == 0 then return false end
    local ok2, data = pcall(function() return HttpService:JSONDecode(raw) end)
    if not ok2 or type(data) ~= "table" then return false end
    applyStateTable(data)
    return true, raw
end

local saveState = function()
    return saveStateToFile(STATE_FILE)
end
local function loadState() return loadStateFromFile(STATE_FILE) end

local function sanitizeConfigName(name)
    name = (name or ""):gsub("[^%w_%-]", "")
    if name == "" then name = "default" end
    return name
end

local function getConfigFile(name)
    return CONFIG_PREFIX .. sanitizeConfigName(name) .. ".json"
end

local function listConfigNames()
    if type(listfiles) ~= "function" then return nil end
    local out  = {}
    local seen = {}

    local function scan(folderArg)
        local ok, files
        if folderArg == nil then
            ok, files = pcall(listfiles)
        else
            ok, files = pcall(listfiles, folderArg)
        end
        if not ok or type(files) ~= "table" then return end

        for _, f in ipairs(files) do
            if type(f) == "string" then
                local base = f:match("([^/\\]+)$") or f
                local n = base:match("^" .. CONFIG_PREFIX .. "(.+)%.json$")
                if n and not seen[n] then
                    seen[n] = true
                    local skip = false
                    if type(readfile) == "function" then
                        local okR, content = pcall(readfile, f)
                        if okR and type(content) == "string" and #content < 3 then
                            skip = true
                        end
                    end
                    if not skip then table.insert(out, n) end
                end
            end
        end
    end

    scan(nil)
    scan("")
    scan("workspace")
    scan(".")

    table.sort(out)
    return out
end

local function saveConfig(name, copyClipboard)
    local filename = getConfigFile(name)
    local ok, encoded = saveStateToFile(filename)
    if not ok then return false, filename end
    pcall(writefile, STATE_FILE, encoded)
    if copyClipboard and type(setclipboard) == "function" then
        pcall(setclipboard, encoded)
    end
    return true, filename
end

local function deleteConfigFile(name)
    local file = getConfigFile(name)
    if type(delfile) == "function" then
        pcall(delfile, file)
    else
        pcall(writefile, file, "{}")
    end
end

local function loadConfig(name)
    local filename = getConfigFile(name)
    local ok, raw = loadStateFromFile(filename)
    if not ok then return false, filename end
    if type(raw) == "string" and raw ~= "" then
        pcall(writefile, STATE_FILE, raw)
    end
    return true, filename
end

saveState = function()
    if S.activeConfig then
        saveConfig(S.activeConfig, false)
    else
        saveStateToFile(STATE_FILE)
    end
end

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
    end
end

local function queueAutoRejoin()
    if not S.autoLoop then return end
    if type(isfile) ~= "function" or not isfile(SCRIPT_FILE) then return false end
    local stub = 'local ok, f = pcall(function() return loadstring(readfile("'
        .. SCRIPT_FILE .. '")) end) if ok and f then pcall(f) end'
    local queued = false
    if syn and type(syn.queue_on_teleport) == "function" then
        local ok = pcall(syn.queue_on_teleport, stub)
        if ok then queued = true end
    end
    if not queued and type(queue_on_teleport) == "function" then
        local ok = pcall(queue_on_teleport, stub)
        if ok then queued = true end
    end
    if not queued and type(queueteleport) == "function" then
        local ok = pcall(queueteleport, stub)
        if ok then queued = true end
    end
    return queued
end

local function fetchServerRegion(jobId)
    if type(game.HttpGet) ~= "function" or not jobId then return nil end
    local url = REGION_API .. "?jobId=" .. tostring(jobId)
    local ok, resp = pcall(function() return game:HttpGet(url) end)
    if not ok or type(resp) ~= "string" or #resp < 5 then return nil end
    local ok2, data = pcall(function() return HttpService:JSONDecode(resp) end)
    if not ok2 or type(data) ~= "table" then return nil end

    local loc = data.location
    if type(loc) == "table" and type(loc.country) == "string" then
        local c = loc.country:lower()
        if c:find("germany")     then return "DE" end
        if c:find("netherlands") then return "NL" end
        if c:find("france")      then return "FR" end
        if c:find("united kingdom") or c:find("uk") then return "GB" end
        if c:find("united states")  then return "US" end
        if c:find("sweden")      then return "SE" end
        if c:find("ireland")     then return "IE" end
        if c:find("finland")     then return "FI" end
        if c:find("poland")      then return "PL" end
        return loc.country
    end

    if type(data.country) == "string" then
        return data.country:upper()
    end
    return nil
end

local function serverHop()
    local placeId = game.PlaceId
    local curJobId = game.JobId
    local MIN_PLAYERS = 5
    local PREFERRED = S.preferredRegions or { "DE", "NL", "FR" }
    local STRICT = S.strictRegionHop == true

    dprint("=== server hop START, placeId=" .. tostring(placeId)
        .. " preferred=" .. table.concat(PREFERRED, ",")
        .. " strict=" .. tostring(STRICT))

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
        if not ok or type(resp) ~= "string" or #resp == 0 then return nil end
        if resp:find("TooManyRequests", 1, true) then return "rate" end
        if resp:sub(1, 1) ~= "{" then return nil end
        local ok2, data = pcall(function() return HttpService:JSONDecode(resp) end)
        if ok2 and type(data) == "table" and type(data.data) == "table" then
            return data
        end
        return nil
    end

    local serverToJoin = nil
    local regionCache = {}
    local totalAttempts = 50

    for attempt = 1, totalAttempts do
        local data = fetchServerList()
        if data == "rate" then
            dprint("attempt " .. attempt .. "/" .. totalAttempts .. ": rate limited, wait 3s")
            task.wait(3)
        elseif data then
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

            if #servers == 0 then
                dprint("attempt " .. attempt .. "/" .. totalAttempts
                    .. ": no >=" .. MIN_PLAYERS .. ", fallback to any")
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

            table.sort(servers, function(a, b) return a.playing > b.playing end)

            local filtered = {}
            local scanned = 0
            for _, srv in ipairs(servers) do
                scanned += 1
                if scanned > 60 then break end
                local reg = regionCache[srv.id]
                if reg == nil then
                    reg = fetchServerRegion(srv.id) or false
                    regionCache[srv.id] = reg
                end
                if reg and reg ~= false and table.find(PREFERRED, reg) then
                    table.insert(filtered, srv)
                    dprint("  ✓ " .. srv.id .. " region=" .. tostring(reg)
                        .. " playing=" .. srv.playing)
                elseif reg and reg ~= false then
                    dprint("  ✗ " .. srv.id .. " region=" .. tostring(reg))
                end
            end

            if #filtered > 0 then
                local pool = math.min(#filtered, 5)
                serverToJoin = filtered[math.random(1, pool)]
                dprint("attempt " .. attempt .. "/" .. totalAttempts
                    .. ": picked " .. serverToJoin.id
                    .. " (" .. serverToJoin.playing .. "/" .. serverToJoin.maxPlayers
                    .. ") region=" .. tostring(regionCache[serverToJoin.id]))
                break
            elseif not STRICT and #servers > 0 then
                local pool = math.min(#servers, 5)
                serverToJoin = servers[math.random(1, pool)]
                dprint("attempt " .. attempt .. "/" .. totalAttempts
                    .. ": strict=false fallback -> "
                    .. serverToJoin.id .. " region=" .. tostring(regionCache[serverToJoin.id]))
                break
            else
                dprint("attempt " .. attempt .. "/" .. totalAttempts
                    .. ": no servers in preferred regions")
            end
        else
            dprint("attempt " .. attempt .. "/" .. totalAttempts .. ": fetch failed")
        end
        if attempt < totalAttempts then task.wait(1.5) end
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

local W, H = 420, 640

gui = Instance.new("ScreenGui")
gui.Name = "CoordHUD"
gui.ResetOnSpawn = false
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
textBox.Text = ""; textBox.PlaceholderText = "текст / имя конфига"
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
    if not status then return end
    pcall(function()
        status.Text = t or ""
        status.TextColor3 = col or Color3.fromRGB(175, 175, 195)
    end)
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
    if not saveInfo then return end
    pcall(function()
        if canSave() then
            local extra = extraText and ("  ·  " .. extraText) or ""
            local regionInfo = " [" .. table.concat(S.preferredRegions, ",") .. "]"
            if S.activeConfig then
                saveInfo.Text = "💾 " .. S.activeConfig .. regionInfo .. extra
                saveInfo.TextColor3 = Color3.fromRGB(50, 190, 100)
            else
                saveInfo.Text = "💾 state.json" .. regionInfo .. extra
                saveInfo.TextColor3 = Color3.fromRGB(255, 175, 100)
            end
        else
            saveInfo.Text = "⚠ save unavailable"
            saveInfo.TextColor3 = Color3.fromRGB(255, 175, 65)
        end
    end)
end

local function updateMouseInfo()
    if not mouseInfo then return end
    pcall(function()
        if not S.currentMouseScreen then
            mouseInfo.Text = "🎯 not picked · " .. tostring(S.currentClickType or "left")
            mouseInfo.TextColor3 = Color3.fromRGB(120, 120, 140)
        else
            local s = S.currentMouseScreen
            local tag = S.currentMouseIsUI and " [UI]" or (S.currentMouseWorld and " [3D]" or "")
            mouseInfo.Text = string.format("🎯(%d,%d)%s · %s",
                math.floor(s.X), math.floor(s.Y), tag, tostring(S.currentClickType))
            mouseInfo.TextColor3 = Color3.fromRGB(255, 175, 65)
        end
    end)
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

    local bcVal = Instance.new("Color3Value")
    bcVal.Name = "_BaseColor"
    bcVal.Value = color
    bcVal.Parent = btn

    btn.MouseEnter:Connect(function()
        pcall(function()
            btn.BackgroundColor3 = bcVal.Value:Lerp(Color3.new(1,1,1), 0.2)
        end)
    end)
    btn.MouseLeave:Connect(function()
        pcall(function()
            btn.BackgroundColor3 = bcVal.Value
        end)
    end)
    if onClick then
        btn.MouseButton1Click:Connect(function() pcall(onClick) end)
    end
    return btn
end

local function setBtnToggle(btn, on, colorOn, colorOff, textOn, textOff)
    if not btn then return end
    pcall(function()
        local newColor = on and colorOn or colorOff
        local bcVal = btn:FindFirstChild("_BaseColor")
        if bcVal then bcVal.Value = newColor end
        btn.BackgroundColor3 = newColor
        btn.TextColor3 = on and Color3.fromRGB(0, 255, 130) or Color3.fromRGB(250, 250, 255)
        if textOn and textOff then btn.Text = on and textOn or textOff end
        local st = btn:FindFirstChildOfClass("UIStroke")
        if not st then
            st = Instance.new("UIStroke")
            st.Thickness = 2
            st.Parent = btn
        end
        st.Color = on and Color3.fromRGB(0, 255, 130) or Color3.fromRGB(110, 110, 140)
        st.Transparency = on and 0 or 0.55
        local dot = btn:FindFirstChild("StateDot")
        if not dot then
            dot = Instance.new("Frame")
            dot.Name = "StateDot"
            dot.Size = UDim2.new(0, 10, 0, 10)
            dot.Position = UDim2.new(0, 4, 0.5, -5)
            dot.BorderSizePixel = 0
            dot.ZIndex = 20
            dot.Parent = btn
            Instance.new("UICorner", dot).CornerRadius = UDim.new(1, 0)
        end
        dot.BackgroundColor3 = on and Color3.fromRGB(0, 255, 100) or Color3.fromRGB(255, 80, 80)
    end)
end

local stopTour, onTourSuccess, goNext, startTour, tryAutoStart

stopTour = function()
    S.tourActive = false
    S.tourIndex = 1
    S.autoTourStarted = false
    stopFly()
    restoreArrivalCamera()
end

onTourSuccess = function()
    local n = #S.points
    S.autoTourStarted = false
    setStatus(string.format("✓ тур завершён (%d точек)", n), Color3.fromRGB(50, 190, 100))
    if S.hopAfterTour then
        task.wait(0.5)
        saveState()
        local hasFile = type(isfile) == "function" and isfile(SCRIPT_FILE)
        local hasQueue = (syn and type(syn.queue_on_teleport) == "function")
            or type(queue_on_teleport) == "function"
            or type(queueteleport) == "function"
        if not hasFile or not hasQueue then
            setStatus("⚠ auto-rejoin unavailable — хоп без возврата", Color3.fromRGB(255, 175, 65))
            task.wait(0.6)
        end
        queueAutoRejoin()
        task.wait(0.3)
        setStatus("⏳ сервер хоп [" .. table.concat(S.preferredRegions, ",") .. "]...", Color3.fromRGB(255, 175, 65))
        local ok = serverHop()
        if not ok then
            setStatus("✗ хоп не удался — жми TOUR чтобы повторить", Color3.fromRGB(225, 75, 75))
        end
    end
end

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
            if pt.hangOnArrive then
                S.tourActive = false
                restoreArrivalCamera()
                if hover and hover.Parent then hover.Velocity = Vector3.zero end
                local curIdx = S.tourIndex
                S.tourIndex = curIdx + 1
                local isLast = (curIdx >= #S.points)
                if S.tourIndex > #S.points then S.tourIndex = 1 end
                if isLast then
                    setStatus(string.format("🧊 HANG #%d (last) — TOUR → сброс", curIdx),
                        Color3.fromRGB(100, 180, 255))
                else
                    setStatus(string.format("🧊 HANG #%d — TOUR → #%d", curIdx, S.tourIndex),
                        Color3.fromRGB(100, 180, 255))
                end
            else
                if hover and hover.Parent then pcall(function() hover:Destroy() end) end
                restoreArrivalCamera()
                if S.tourActive then
                    S.tourIndex = S.tourIndex + 1
                    goNext()
                end
            end
        end)
    end)
    if not ok then
        S.tourActive = false
        setStatus("✗ нет персонажа", Color3.fromRGB(225, 75, 75))
    end
end

startTour = function()
    if #S.points == 0 then
        setStatus("✗ нет точек", Color3.fromRGB(225, 75, 75)); return
    end
    if S.tourActive then
        setStatus("уже идёт", Color3.fromRGB(255, 175, 65)); return
    end
    if S.tourIndex < 1 or S.tourIndex > #S.points then S.tourIndex = 1 end
    S.tourActive = true
    goNext()
end

tryAutoStart = function()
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
        for i = 5, 1, -1 do
            if not S.autoLoop then
                setStatus("авто-старт отменён", Color3.fromRGB(120, 120, 140))
                S.autoTourStarted = false
                return
            end
            setStatus(string.format("авто-старт через %dс", i), Color3.fromRGB(0, 195, 255))
            task.wait(1)
        end
        if not S.autoLoop then
            setStatus("авто-старт отменён", Color3.fromRGB(120, 120, 140))
            S.autoTourStarted = false
            return
        end
        setStatus("авто-старт тура...", Color3.fromRGB(0, 195, 255))
        task.wait(0.3)
        if not S.autoLoop then S.autoTourStarted = false; return end
        startTour()
    end)
end

local loopBtn = makeBtn(8, 172, (W - 16)/2 - 2, 26,
    "AutoLoop: OFF", Color3.fromRGB(60, 90, 130),
    function()
        pcall(function() textBox:ReleaseFocus() end)
        S.autoLoop = not S.autoLoop
        setBtnToggle(loopBtn, S.autoLoop,
            Color3.fromRGB(40, 220, 90), Color3.fromRGB(60, 90, 130),
            "AutoLoop: ON", "AutoLoop: OFF")
        saveState()
        if S.autoLoop then
            if #S.points == 0 then
                setStatus("AutoLoop ON, но нет точек", Color3.fromRGB(255, 175, 65))
            elseif S.tourActive then
                setStatus("AutoLoop ON (тур уже идёт)", Color3.fromRGB(50, 190, 100))
            else
                setStatus("AutoLoop ON — авто-старт через 5с", Color3.fromRGB(0, 195, 255))
                S.autoTourStarted = false
                tryAutoStart()
            end
        else
            setStatus("AutoLoop OFF", Color3.fromRGB(120, 120, 140))
        end
    end)

local hopBtn = makeBtn((W - 16)/2 + 10, 172, (W - 16)/2 - 2, 26,
    "Hop after tour: OFF", Color3.fromRGB(60, 90, 130),
    function()
        pcall(function() textBox:ReleaseFocus() end)
        S.hopAfterTour = not S.hopAfterTour
        setBtnToggle(hopBtn, S.hopAfterTour,
            Color3.fromRGB(40, 220, 90), Color3.fromRGB(60, 90, 130),
            "Hop after tour: ON", "Hop after tour: OFF")
        saveState()
        if S.hopAfterTour then
            setStatus("Hop ON [" .. table.concat(S.preferredRegions, ",") .. "]", Color3.fromRGB(50, 190, 100))
        else
            setStatus("Hop OFF", Color3.fromRGB(120, 120, 140))
        end
    end)

local btnY = 204
local btnW = (W - 48) / 5
local coordsBtn = makeBtn(8,            btnY, btnW, 30, "📍 COORDS", Color3.fromRGB(200, 160, 50))
local addBtn    = makeBtn(16 + btnW,    btnY, btnW, 30, "＋ ADD",   Color3.fromRGB(50, 190, 100))
local tourBtn   = makeBtn(24 + btnW*2,  btnY, btnW, 30, "▶ TOUR",  Color3.fromRGB(0, 140, 200))
local stopBtn   = makeBtn(32 + btnW*3,  btnY, btnW, 30, "⏹ STOP",  Color3.fromRGB(145, 65, 65))
local clearBtn  = makeBtn(40 + btnW*4,  btnY, btnW, 30, "🗑 CLEAR", Color3.fromRGB(110, 45, 110))

local scrollList = Instance.new("ScrollingFrame")
scrollList.Size = UDim2.new(1, -16, 1, -324)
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

local function renderList()
    local ok, err = pcall(function()
        for _, c in ipairs(scrollList:GetChildren()) do
            if c:IsA("Frame") then c:Destroy() end
        end
        for i, pt in ipairs(S.points) do
            if pt and pt.pos then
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
                upBtn.Font = Enum.Font.GothamBold; upBtn.TextSize = 10
                upBtn.AutoButtonColor = false; upBtn.Parent = row
                Instance.new("UICorner", upBtn).CornerRadius = UDim.new(0, 3)
                if i > 1 then
                    upBtn.MouseButton1Click:Connect(function()
                        pcall(function()
                            if not S.points[i] or not S.points[i-1] then return end
                            S.points[i], S.points[i-1] = S.points[i-1], S.points[i]
                            renderList(); saveState()
                            setStatus(string.format("↕ #%d ↔ #%d", i, i-1), Color3.fromRGB(0, 195, 255))
                        end)
                    end)
                end

                local downBtn = Instance.new("TextButton")
                downBtn.Size = UDim2.new(0, 16, 0, 16)
                downBtn.Position = UDim2.new(0, 2, 0.5, 4)
                downBtn.BackgroundColor3 = (i < #S.points) and Color3.fromRGB(60, 110, 160) or Color3.fromRGB(42, 42, 52)
                downBtn.BackgroundTransparency = 0.1; downBtn.BorderSizePixel = 0
                downBtn.Text = "▼"
                downBtn.TextColor3 = (i < #S.points) and Color3.fromRGB(250, 250, 255) or Color3.fromRGB(85, 85, 105)
                downBtn.Font = Enum.Font.GothamBold; downBtn.TextSize = 10
                downBtn.AutoButtonColor = false; downBtn.Parent = row
                Instance.new("UICorner", downBtn).CornerRadius = UDim.new(0, 3)
                if i < #S.points then
                    downBtn.MouseButton1Click:Connect(function()
                        pcall(function()
                            if not S.points[i] or not S.points[i+1] then return end
                            S.points[i], S.points[i+1] = S.points[i+1], S.points[i]
                            renderList(); saveState()
                            setStatus(string.format("↕ #%d ↔ #%d", i, i+1), Color3.fromRGB(0, 195, 255))
                        end)
                    end)
                end

                local idx = Instance.new("TextLabel")
                idx.Size = UDim2.new(0, 22, 0, 20)
                idx.Position = UDim2.new(0, 20, 0.5, -10)
                idx.BackgroundTransparency = 1; idx.Text = "#" .. i
                idx.TextColor3 = Color3.fromRGB(0, 195, 255)
                idx.Font = Enum.Font.GothamBold; idx.TextSize = 11
                idx.TextXAlignment = Enum.TextXAlignment.Left; idx.Parent = row

                local hangToggle = Instance.new("TextButton")
                hangToggle.Size = UDim2.new(0, 20, 0, 18)
                hangToggle.Position = UDim2.new(0, 42, 0.5, -9)
                hangToggle.BackgroundColor3 = pt.hangOnArrive
                    and Color3.fromRGB(60, 130, 220)
                    or Color3.fromRGB(45, 45, 55)
                hangToggle.BackgroundTransparency = 0.1
                hangToggle.BorderSizePixel = 0
                hangToggle.Text = "❄"
                hangToggle.TextColor3 = pt.hangOnArrive
                    and Color3.fromRGB(220, 240, 255)
                    or Color3.fromRGB(90, 90, 110)
                hangToggle.Font = Enum.Font.GothamBold
                hangToggle.TextSize = 11
                hangToggle.AutoButtonColor = false
                hangToggle.Parent = row
                Instance.new("UICorner", hangToggle).CornerRadius = UDim.new(0, 4)
                hangToggle.MouseButton1Click:Connect(function()
                    pcall(function()
                        if not S.points[i] then return end
                        S.points[i].hangOnArrive = not S.points[i].hangOnArrive
                        renderList(); saveState()
                        if S.points[i].hangOnArrive then
                            setStatus(string.format("❄ #%d — зависну после прибытия", i), Color3.fromRGB(100, 180, 255))
                        else
                            setStatus(string.format("❄ #%d — обычная точка", i), Color3.fromRGB(120, 120, 140))
                        end
                    end)
                end)

                local coordsLbl = Instance.new("TextLabel")
                coordsLbl.Size = UDim2.new(1, -176, 0, 16)
                coordsLbl.Position = UDim2.new(0, 66, 0, 2)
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
                if pt.hangOnArrive then table.insert(parts, "❄") end
                if pt.key then table.insert(parts, "⚡" .. pt.key.Name .. "(" .. holdStr .. ")") end
                if (pt.mouseScreen or pt.mouseWorld) and pt.clickType ~= "none" then
                    table.insert(parts, pt.mouseIsUI and "🎯UI" or "🎯")
                end
                if pt.text and #pt.text > 0 then
                    table.insert(parts, '"' .. pt.text .. '"' .. (pt.enter and "↵" or ""))
                end
                if #parts == 0 then parts = { "📍 coords only" } end

                local actionLbl = Instance.new("TextLabel")
                actionLbl.Size = UDim2.new(1, -176, 0, 14)
                actionLbl.Position = UDim2.new(0, 66, 0, 20)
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
                mouseLbl.Size = UDim2.new(1, -176, 0, 14)
                mouseLbl.Position = UDim2.new(0, 66, 0, 36)
                mouseLbl.BackgroundTransparency = 1; mouseLbl.Text = mouseStr
                mouseLbl.TextColor3 = pt.mouseScreen and Color3.fromRGB(140, 220, 255) or Color3.fromRGB(90, 90, 110)
                mouseLbl.Font = Enum.Font.Code; mouseLbl.TextSize = 9
                mouseLbl.TextXAlignment = Enum.TextXAlignment.Left
                mouseLbl.TextTruncate = Enum.TextTruncate.AtEnd; mouseLbl.Parent = row

                if pt.mouseScreen or pt.mouseWorld then
                    local rmMouse = Instance.new("TextButton")
                    rmMouse.Size = UDim2.new(0, 24, 0, 24)
                    rmMouse.Position = UDim2.new(1, -98, 0.5, -12)
                    rmMouse.BackgroundColor3 = Color3.fromRGB(255, 140, 40)
                    rmMouse.BackgroundTransparency = 0.1
                    rmMouse.BorderSizePixel = 0; rmMouse.Text = "✕"
                    rmMouse.TextColor3 = Color3.fromRGB(255, 255, 255)
                    rmMouse.Font = Enum.Font.GothamBold; rmMouse.TextSize = 11
                    rmMouse.AutoButtonColor = false; rmMouse.Parent = row
                    Instance.new("UICorner", rmMouse).CornerRadius = UDim.new(0, 4)
                    rmMouse.MouseButton1Click:Connect(function()
                        pcall(function()
                            if not S.points[i] then return end
                            S.points[i].mouseScreen = nil
                            S.points[i].mouseWorld = nil
                            S.points[i].mouseIsUI = false
                            S.points[i].clickType = "none"
                            renderList(); saveState()
                            setStatus(string.format("✕ mouse removed #%d", i), Color3.fromRGB(255, 140, 40))
                        end)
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
                    pcall(function()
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
                                if ptCopy.hangOnArrive then
                                    restoreArrivalCamera()
                                    if hover and hover.Parent then hover.Velocity = Vector3.zero end
                                    setStatus(string.format("🧊 HANG #%d — TOUR/STOP", i),
                                        Color3.fromRGB(100, 180, 255))
                                else
                                    if hover and hover.Parent then pcall(function() hover:Destroy() end) end
                                    restoreArrivalCamera()
                                    setStatus(string.format("✓ #%d готово", i), Color3.fromRGB(50, 190, 100))
                                end
                            end)
                        end)
                    end)
                end)

                delBtn.MouseButton1Click:Connect(function()
                    pcall(function()
                        if S.tourActive then S.tourActive = false; stopFly() end
                        table.remove(S.points, i)
                        renderList(); saveState()
                        setStatus(string.format("удалено · всего: %d", #S.points))
                    end)
                end)
            end
        end
    end)
    if not ok then
        warn("[CoordHUD] renderList error: " .. tostring(err))
    end
end

local autoBtn = nil
local hangBtn = nil

local function applyLoadedToUi()
    renderList()
    setBtnToggle(loopBtn, S.autoLoop, Color3.fromRGB(40, 220, 90), Color3.fromRGB(60, 90, 130),
        "AutoLoop: ON", "AutoLoop: OFF")
    setBtnToggle(hopBtn, S.hopAfterTour, Color3.fromRGB(40, 220, 90), Color3.fromRGB(60, 90, 130),
        "Hop after tour: ON", "Hop after tour: OFF")
    if S.currentKey then keyBtn.Text = S.currentKey.Name else keyBtn.Text = "NONE" end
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
    updateSaveInfo()
    if autoBtn then
        setBtnToggle(autoBtn, S.autoLoad, Color3.fromRGB(40, 220, 90), Color3.fromRGB(90, 90, 130),
            "AUTO: ON", "AUTO: OFF")
    end
    if hangBtn then
        setBtnToggle(hangBtn, S.hangOnArrive, Color3.fromRGB(100, 180, 255), Color3.fromRGB(90, 90, 130),
            "HANG: ON", "HANG: OFF")
    end
end

local cfgPicker = nil
local renderCfgPicker = nil

local cfgBtnW = (W - 32) / 5   -- 5 кнопок: SAVE / LOAD / LIST / AUTO / HANG

local saveCfgBtn = makeBtn(8, 580, cfgBtnW, 24, "💾 SAVE", Color3.fromRGB(50, 130, 90),
    function()
        textBox:ReleaseFocus()
        local name = textBox.Text
        if name == "" then name = "default" end
        name = sanitizeConfigName(name)
        textBox.Text = name
        S.activeConfig = name
        local ok = saveConfig(name, true)
        if ok then
            updateSaveInfo()
            setStatus("💾 сохранено → " .. name, Color3.fromRGB(50, 190, 100))
            if renderCfgPicker then renderCfgPicker() end
        else
            S.activeConfig = nil
            setStatus("✗ ошибка сохранения", Color3.fromRGB(225, 75, 75))
        end
    end)

local loadCfgBtn = makeBtn(8 + (cfgBtnW + 4), 580, cfgBtnW, 24, "📂 LOAD", Color3.fromRGB(80, 100, 160),
    function()
        textBox:ReleaseFocus()
        local name = textBox.Text
        if name == "" then
            if cfgPicker then
                cfgPicker.Visible = true
                if renderCfgPicker then renderCfgPicker() end
                setStatus("📋 выбери конфиг", Color3.fromRGB(0, 195, 255))
            end
            return
        end
        name = sanitizeConfigName(name)
        local ok = loadConfig(name)
        if ok then
            S.activeConfig = name
            textBox.Text = name
            applyLoadedToUi()
            setStatus("📂 загружено: " .. name .. " (" .. #S.points .. " pts)", Color3.fromRGB(50, 190, 100))
            if renderCfgPicker then renderCfgPicker() end
        else
            setStatus("✗ не найден: " .. name, Color3.fromRGB(225, 75, 75))
        end
    end)

local configsBtn = makeBtn(8 + (cfgBtnW + 4) * 2, 580, cfgBtnW, 24, "📋 LIST", Color3.fromRGB(0, 140, 200),
    function()
        textBox:ReleaseFocus()
        if cfgPicker then
            cfgPicker.Visible = not cfgPicker.Visible
            if cfgPicker.Visible and renderCfgPicker then renderCfgPicker() end
        end
    end)

autoBtn = makeBtn(8 + (cfgBtnW + 4) * 3, 580, cfgBtnW, 24, "AUTO: ON", Color3.fromRGB(90, 90, 130),
    function()
        textBox:ReleaseFocus()
        S.autoLoad = not S.autoLoad
        setBtnToggle(autoBtn, S.autoLoad,
            Color3.fromRGB(40, 220, 90), Color3.fromRGB(90, 90, 130),
            "AUTO: ON", "AUTO: OFF")
        saveState()
        setStatus("AutoLoad: " .. (S.autoLoad and "ON" or "OFF"),
            S.autoLoad and Color3.fromRGB(50, 190, 100) or Color3.fromRGB(120, 120, 140))
    end)

hangBtn = makeBtn(8 + (cfgBtnW + 4) * 4, 580, cfgBtnW, 24, "HANG: OFF", Color3.fromRGB(90, 90, 130),
    function()
        textBox:ReleaseFocus()
        S.hangOnArrive = not S.hangOnArrive
        setBtnToggle(hangBtn, S.hangOnArrive,
            Color3.fromRGB(100, 180, 255), Color3.fromRGB(90, 90, 130),
            "HANG: ON", "HANG: OFF")
        saveState()
        if S.hangOnArrive then
            setStatus("HANG ON — новые точки будут с ❄", Color3.fromRGB(100, 180, 255))
        else
            setStatus("HANG OFF — новые точки без ❄", Color3.fromRGB(120, 120, 140))
        end
    end)

do
    cfgPicker = Instance.new("Frame")
    cfgPicker.Name = "ConfigPicker"
    cfgPicker.Size = UDim2.new(0, 260, 0, 340)
    cfgPicker.Position = UDim2.new(0, W + 40, 0, 40)
    cfgPicker.BackgroundColor3 = Color3.fromRGB(22, 22, 30)
    cfgPicker.BackgroundTransparency = 0.05
    cfgPicker.BorderSizePixel = 0
    cfgPicker.Visible = false
    cfgPicker.ZIndex = 100
    cfgPicker.Parent = gui
    Instance.new("UICorner", cfgPicker).CornerRadius = UDim.new(0, 10)

    local cps = Instance.new("UIStroke")
    cps.Color = Color3.fromRGB(0, 195, 255)
    cps.Thickness = 1.5
    cps.Transparency = 0.35
    cps.Parent = cfgPicker

    local cpTitle = Instance.new("TextLabel")
    cpTitle.Size = UDim2.new(1, 0, 0, 26)
    cpTitle.BackgroundColor3 = Color3.fromRGB(35, 35, 48)
    cpTitle.BackgroundTransparency = 0.3
    cpTitle.BorderSizePixel = 0
    cpTitle.Text = "📋 CONFIGS"
    cpTitle.TextColor3 = Color3.fromRGB(0, 195, 255)
    cpTitle.Font = Enum.Font.GothamBold
    cpTitle.TextSize = 12
    cpTitle.ZIndex = 101
    cpTitle.Parent = cfgPicker
    Instance.new("UICorner", cpTitle).CornerRadius = UDim.new(0, 10)

    local cpClose = Instance.new("TextButton")
    cpClose.Size = UDim2.new(0, 22, 0, 22)
    cpClose.Position = UDim2.new(1, -26, 0, 2)
    cpClose.BackgroundColor3 = Color3.fromRGB(145, 65, 65)
    cpClose.BackgroundTransparency = 0.1
    cpClose.BorderSizePixel = 0
    cpClose.Text = "×"
    cpClose.TextColor3 = Color3.fromRGB(255, 255, 255)
    cpClose.Font = Enum.Font.GothamBold
    cpClose.TextSize = 14
    cpClose.ZIndex = 102
    cpClose.Parent = cfgPicker
    Instance.new("UICorner", cpClose).CornerRadius = UDim.new(0, 4)
    cpClose.MouseButton1Click:Connect(function()
        pcall(function() cfgPicker.Visible = false end)
    end)

    local cpScroll = Instance.new("ScrollingFrame")
    cpScroll.Size = UDim2.new(1, -16, 1, -38)
    cpScroll.Position = UDim2.new(0, 8, 0, 32)
    cpScroll.BackgroundTransparency = 1
    cpScroll.BorderSizePixel = 0
    cpScroll.ScrollBarThickness = 4
    cpScroll.ScrollBarImageColor3 = Color3.fromRGB(0, 195, 255)
    cpScroll.AutomaticCanvasSize = Enum.AutomaticSize.Y
    cpScroll.CanvasSize = UDim2.new(0, 0, 0, 0)
    cpScroll.ZIndex = 101
    cpScroll.Parent = cfgPicker

    local cpLayout = Instance.new("UIListLayout")
    cpLayout.Padding = UDim.new(0, 4)
    cpLayout.SortOrder = Enum.SortOrder.LayoutOrder
    cpLayout.Parent = cpScroll

    renderCfgPicker = function()
        pcall(function()
            for _, c in ipairs(cpScroll:GetChildren()) do
                if c:IsA("Frame") then c:Destroy() end
            end
            local names = listConfigNames() or {}
            if #names == 0 then
                local empty = Instance.new("TextLabel")
                empty.Size = UDim2.new(1, 0, 0, 30)
                empty.BackgroundTransparency = 1
                empty.Text = "конфигов нет"
                empty.TextColor3 = Color3.fromRGB(120, 120, 140)
                empty.Font = Enum.Font.Gotham
                empty.TextSize = 11
                empty.ZIndex = 102
                empty.Parent = cpScroll
                return
            end
            table.sort(names)
            for i, name in ipairs(names) do
                local isActive = (name == S.activeConfig)
                local row = Instance.new("Frame")
                row.Size = UDim2.new(1, 0, 0, 28)
                row.LayoutOrder = i
                row.BackgroundColor3 = isActive
                    and Color3.fromRGB(40, 90, 60)
                    or Color3.fromRGB(35, 35, 45)
                row.BackgroundTransparency = 0.2
                row.BorderSizePixel = 0
                row.ZIndex = 102
                row.Parent = cpScroll
                Instance.new("UICorner", row).CornerRadius = UDim.new(0, 5)

                local activeDot = Instance.new("Frame")
                activeDot.Size = UDim2.new(0, 8, 0, 8)
                activeDot.Position = UDim2.new(0, 6, 0.5, -4)
                activeDot.BorderSizePixel = 0
                activeDot.BackgroundColor3 = isActive
                    and Color3.fromRGB(0, 255, 100)
                    or Color3.fromRGB(80, 80, 100)
                activeDot.ZIndex = 103
                activeDot.Parent = row
                Instance.new("UICorner", activeDot).CornerRadius = UDim.new(1, 0)

                local nameLbl = Instance.new("TextLabel")
                nameLbl.Size = UDim2.new(1, -74, 1, 0)
                nameLbl.Position = UDim2.new(0, 20, 0, 0)
                nameLbl.BackgroundTransparency = 1
                nameLbl.Text = name
                nameLbl.TextColor3 = isActive
                    and Color3.fromRGB(120, 255, 150)
                    or Color3.fromRGB(220, 220, 235)
                nameLbl.Font = Enum.Font.Code
                nameLbl.TextSize = 11
                nameLbl.TextXAlignment = Enum.TextXAlignment.Left
                nameLbl.TextTruncate = Enum.TextTruncate.AtEnd
                nameLbl.ZIndex = 103
                nameLbl.Parent = row

                local loadBtn = Instance.new("TextButton")
                loadBtn.Size = UDim2.new(0, 44, 0, 20)
                loadBtn.Position = UDim2.new(1, -70, 0, 4)
                loadBtn.BackgroundColor3 = isActive
                    and Color3.fromRGB(40, 160, 90)
                    or Color3.fromRGB(0, 140, 200)
                loadBtn.BorderSizePixel = 0
                loadBtn.Text = isActive and "✓" or "LOAD"
                loadBtn.TextColor3 = Color3.fromRGB(255, 255, 255)
                loadBtn.Font = Enum.Font.GothamBold
                loadBtn.TextSize = 9
                loadBtn.ZIndex = 104
                loadBtn.Parent = row
                Instance.new("UICorner", loadBtn).CornerRadius = UDim.new(0, 4)

                local delBtn = Instance.new("TextButton")
                delBtn.Size = UDim2.new(0, 22, 0, 20)
                delBtn.Position = UDim2.new(1, -24, 0, 4)
                delBtn.BackgroundColor3 = Color3.fromRGB(145, 65, 65)
                delBtn.BorderSizePixel = 0
                delBtn.Text = "×"
                delBtn.TextColor3 = Color3.fromRGB(255, 255, 255)
                delBtn.Font = Enum.Font.GothamBold
                delBtn.TextSize = 13
                delBtn.ZIndex = 104
                delBtn.Parent = row
                Instance.new("UICorner", delBtn).CornerRadius = UDim.new(0, 4)

                loadBtn.MouseButton1Click:Connect(function()
                    pcall(function()
                        local ok = loadConfig(name)
                        if ok then
                            S.activeConfig = name
                            textBox.Text = name
                            applyLoadedToUi()
                            cfgPicker.Visible = false
                            setStatus("📂 " .. name .. " (" .. #S.points .. " pts)", Color3.fromRGB(50, 190, 100))
                        else
                            setStatus("✗ не удалось: " .. name, Color3.fromRGB(225, 75, 75))
                        end
                    end)
                end)

                delBtn.MouseButton1Click:Connect(function()
                    pcall(function()
                        deleteConfigFile(name)
                        if S.activeConfig == name then
                            S.activeConfig = nil
                            saveStateToFile(STATE_FILE)
                        end
                        renderCfgPicker()
                        updateSaveInfo()
                        setStatus("🗑 удалён: " .. name, Color3.fromRGB(255, 175, 65))
                    end)
                end)
            end
        end)
    end
end

enterToggle.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    S.currentEnter = not S.currentEnter
    enterToggle.Text = (S.currentEnter and "☑" or "☐") .. " Enter"
    enterToggle.TextColor3 = S.currentEnter and Color3.fromRGB(50, 190, 100) or Color3.fromRGB(175, 175, 195)
    saveState()
end)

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
    setStatus("кликни по миру/полю", Color3.fromRGB(255, 175, 65))
end)

clearMouseBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    if not S.currentMouseScreen and not S.currentMouseWorld then
        setStatus("🎯 и так пусто", Color3.fromRGB(120, 120, 140)); return
    end
    S.currentMouseScreen = nil
    S.currentMouseWorld = nil
    S.currentMouseIsUI = false
    updateMouseInfo()
    setStatus("🎯 mouse cleared", Color3.fromRGB(255, 140, 40))
end)

-- COORDS: новая точка получает hangOnArrive = S.hangOnArrive (режим из кнопки HANG)
coordsBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    local hrp = getRoot()
    if not hrp then setStatus("✗ нет персонажа", Color3.fromRGB(225, 75, 75)); return end
    local cam = workspace.CurrentCamera
    table.insert(S.points, {
        pos = hrp.Position, cf = hrp.CFrame,
        camCF = cam and cam.CFrame or nil,
        fov = cam and cam.FieldOfView or nil,
        key = nil, keyHold = 0,
        text = "", enter = false,
        mouseScreen = nil, mouseWorld = nil, mouseIsUI = false,
        clickType = "none",
        hangOnArrive = S.hangOnArrive == true,
    })
    renderList(); saveState()
    local hangTag = S.hangOnArrive and " ❄" or ""
    setStatus(string.format("📍 координата #%d%s", #S.points, hangTag), Color3.fromRGB(50, 190, 100))
end)

-- ADD: новая точка получает hangOnArrive = S.hangOnArrive
addBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    local hrp = getRoot()
    if not hrp then setStatus("✗ нет персонажа", Color3.fromRGB(225, 75, 75)); return end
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
        hangOnArrive = S.hangOnArrive == true,
    })
    renderList(); saveState()
    local hangTag = S.hangOnArrive and " ❄" or ""
    setStatus(string.format("＋ добавлено #%d%s", #S.points, hangTag), Color3.fromRGB(50, 190, 100))
end)

tourBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    startTour()
end)

stopBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    local didSomething = false
    if S.tourActive then stopTour(); didSomething = true end
    if S.flyActive then
        stopFly(); restoreArrivalCamera(); didSomething = true
    else
        local hrp = getRoot()
        if hrp and hrp:FindFirstChild("CoordHUD_Hover") then
            stopFly(); restoreArrivalCamera(); didSomething = true
        end
    end
    if S.autoLoop or S.hopAfterTour then
        S.autoLoop = false
        S.hopAfterTour = false
        setBtnToggle(loopBtn, false, Color3.fromRGB(40, 220, 90), Color3.fromRGB(60, 90, 130),
            "AutoLoop: ON", "AutoLoop: OFF")
        setBtnToggle(hopBtn, false, Color3.fromRGB(40, 220, 90), Color3.fromRGB(60, 90, 130),
            "Hop after tour: ON", "Hop after tour: OFF")
        saveState()
        didSomething = true
    end
    if didSomething then
        setStatus("⏹ всё выключено + сохранено", Color3.fromRGB(255, 175, 65))
    else
        setStatus("уже всё выключено", Color3.fromRGB(120, 120, 140))
    end
end)

clearBtn.MouseButton1Click:Connect(function()
    if #S.points == 0 then setStatus("уже пусто"); return end
    stopTour()
    S.points = {}
    renderList(); saveState()
    setStatus("очищено")
end)

keyBtn.MouseButton1Click:Connect(function()
    textBox:ReleaseFocus()
    S.rebindMode = true
    keyBtn.Text = "..."
    keyBtn.BackgroundColor3 = Color3.fromRGB(255, 175, 65)
    setStatus("нажми клавишу (Esc=отмена, Bksp=без)", Color3.fromRGB(255, 175, 65))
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
        if input.KeyCode == Enum.KeyCode.F1 then
            if S.tourActive then stopTour() end
            if S.flyActive then stopFly(); restoreArrivalCamera() end
            S.autoLoop = false
            S.hopAfterTour = false
            setBtnToggle(loopBtn, false, Color3.fromRGB(40, 220, 90), Color3.fromRGB(60, 90, 130),
                "AutoLoop: ON", "AutoLoop: OFF")
            setBtnToggle(hopBtn, false, Color3.fromRGB(40, 220, 90), Color3.fromRGB(60, 90, 130),
                "Hop after tour: ON", "Hop after tour: OFF")
            saveState()
            setStatus("⏹ F1: всё выключено + сохранено", Color3.fromRGB(255, 175, 65))
            return
        end
    end
end)

RunService.RenderStepped:Connect(function(dt)
    pcall(function()
        local hrp = getRoot()
        if hrp then
            local p = hrp.Position
            if xLabel then xLabel.Text = string.format("%.2f", p.X) end
            if yLabel then yLabel.Text = string.format("%.2f", p.Y) end
            if zLabel then zLabel.Text = string.format("%.2f", p.Z) end
        else
            if xLabel then xLabel.Text = "—" end
            if yLabel then yLabel.Text = "—" end
            if zLabel then zLabel.Text = "—" end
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
end)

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
-- v4.2.5: старт + автозагрузка активного конфига
--=====================================================================
if loadState() then
    local _savedAutoLoad = S.autoLoad
    if _savedAutoLoad and S.activeConfig then
        local okAuto = loadConfig(S.activeConfig)
        if okAuto then
            textBox.Text = S.activeConfig
            dprint("auto-loaded config: " .. S.activeConfig .. " (" .. #S.points .. " pts)")
        else
            dprint("auto-load failed for: " .. S.activeConfig)
        end
    end
    S.autoLoad = _savedAutoLoad
    applyLoadedToUi()
    local cfgTag = S.activeConfig and (" [" .. S.activeConfig .. "]") or ""
    setStatus("готов · загружено " .. #S.points .. " точек" .. cfgTag, Color3.fromRGB(50, 190, 100))
else
    renderList()
    updateSaveInfo("new session")
    setStatus("готов · F4 pick · F1 stop · hop → DE/NL/FR")
end
updateMouseInfo()

setBtnToggle(loopBtn, S.autoLoop, Color3.fromRGB(40, 220, 90), Color3.fromRGB(60, 90, 130),
    "AutoLoop: ON", "AutoLoop: OFF")
setBtnToggle(hopBtn, S.hopAfterTour, Color3.fromRGB(40, 220, 90), Color3.fromRGB(60, 90, 130),
    "Hop after tour: ON", "Hop after tour: OFF")
if autoBtn then
    setBtnToggle(autoBtn, S.autoLoad, Color3.fromRGB(40, 220, 90), Color3.fromRGB(90, 90, 130),
        "AUTO: ON", "AUTO: OFF")
end
if hangBtn then
    setBtnToggle(hangBtn, S.hangOnArrive, Color3.fromRGB(100, 180, 255), Color3.fromRGB(90, 90, 130),
        "HANG: ON", "HANG: OFF")
end

tryAutoStart()

print("[CoordHUD] PATCH v4.2.5: HANG = режим для новых точек, per-point ❄, 50 попыток хопа")
print("[CoordHUD] server hop filter regions=" .. table.concat(S.preferredRegions, ",")
    .. " strict=" .. tostring(S.strictRegionHop))
