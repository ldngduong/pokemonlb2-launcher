local magic, heartbeat, pointer = 0x023b85e0, 0x023b85e4, 0x023b85e8
local arena_limit = 0x023a8b60
local read = drastic.get_ds_memory_arm9_32
local write = drastic.set_ds_memory_arm9_32
local frame, sent, routes = 0, {}, {}
local session
local capacity = 1536
local stride = capacity + 20
local roots = {
    "/data/user/0/com.dsemu.drastic/files/DraStic/",
    "/data/user/0/com.dsemu.drastic/files/"
}

if embeddedRoot then table.insert(roots, 1, embeddedRoot) end

function on_load()
    frame, sent, routes = 0, {}, {}
    session = math.random(1, 0x3fffffff) ~ (((os and os.time and os.time() or 0) & 0x7fff) << 16)
    table.insert(roots, 1, drastic.get_path() .. "/")
end

function on_frame_update()
    frame = frame + 1
    if frame % 180 == 0 then
        for _, path in ipairs(roots) do
            local file = io.open(path .. "legend-private-status", "wb")
            if file then
                file:write(string.format("%08x %08x %08x %08x\n", frame, read(magic), read(heartbeat), read(pointer)))
                file:close()
                break
            end
        end
    end
    if frame % 2 ~= 0 or read(magic) ~= 0x44535231 then return end
    write(heartbeat, frame)
    local address = read(pointer)
    if address < 0x02004000 or address + 2 * stride > arena_limit then return end
    for slot = 1, 2 do
        local channel = address + (slot - 1) * stride
        local ticket, operation, size = read(channel), read(channel + 4), read(channel + 8)
        if ticket ~= read(channel + 12) and operation >= 1 and operation <= 4 and size <= capacity then
            local prefix = "legend-private-" .. slot
            if sent[slot] ~= ticket then
                local request
                for _, path in ipairs(roots) do
                    request = io.open(path .. prefix .. ".tx", "r+b")
                    if request then routes[slot] = path; break end
                end
                if request then
                    local words = {}
                    if operation == 2 then
                        for off = 0, size - 1, 4 do
                            words[#words + 1] = string.pack("<I4", read(channel + 20 + off) & 0xffffffff)
                        end
                    end
                    local payload = table.concat(words):sub(1, size)
                    local written = request:write(string.pack("<I4I4I4I4", session, ticket, operation, size), payload)
                    if request:close() and written then sent[slot] = ticket end
                end
            end
            local file = routes[slot] and io.open(routes[slot] .. prefix .. ".rx", "rb")
            if file then
                local header = file:read(16)
                if header and #header == 16 then
                    local identity, reply, result, length = string.unpack("<I4I4i4I4", header)
                    if identity == session and reply == ticket and length <= size and length <= capacity then
                        local data = length > 0 and file:read(length) or ""
                        if data and #data == length and (operation ~= 3 or length == math.max(result, 0)) then
                            data = data .. string.rep("\0", (-length) % 4)
                            for off = 0, length - 1, 4 do
                                local word = string.unpack("<I4", data, off + 1)
                                write(channel + 20 + off, word)
                            end
                            write(channel + 16, result & 0xffffffff)
                            write(channel + 12, ticket)
                        end
                    end
                end
                file:close()
            end
        end
    end
end
