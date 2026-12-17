package me.magnum.melonds.legend

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

fun main(args: Array<String>) {
    val (base, target, folder) = args.map { File(it) }
    val meta = File(folder,RomDelta.META)
    val patch = File(folder,RomDelta.PATCH)
    val j = JSONObject(meta.readText())
    val stop = AtomicBoolean(false)
    val files = listOf(meta,patch,target).associateBy { it.name }
    val assets = files.mapValues { (name,f) -> JSONObject().put("name",name)
        .put("browser_download_url",name).put("size",f.length()).put("digest","sha256:"+RomDelta.digest(f,stop)) }
    val release = RemoteReleaseInfo(j.getString("to"),target.name,target.name,target.length(),"",assets)
    val dst = File.createTempFile("rom-qa", ".part",folder)
    try {
        for (case in listOf("patch","cancel","corrupt","skip","no-assets","short-full","wrong-base","bad-full")) {
            stop.set(false)
            val requests = mutableListOf<String>()
            val result = runCatching {
                RomDelta.prepare(if (case in listOf("no-assets","short-full","bad-full")) release.copy(assets=assets.filterKeys { it==target.name }) else release,
                    if (case=="wrong-base") target else base, if (case=="skip") "Beta 0" else j.getString("from"),
                    dst,stop, {}) { url, path, _ ->
                    requests.add(url)
                    if (url == patch.name && case=="cancel") stop.set(true)
                    if ((url==patch.name && case=="corrupt") || (url==target.name && case=="short-full"))
                        path.writeText("bad")
                    else files.getValue(url).copyTo(path,true)
                    if (url==target.name && case=="bad-full") java.io.RandomAccessFile(path,"rw").use { it.write(0) }
                }
            }
            if (case in listOf("cancel","short-full","bad-full")) {
                check(result.isFailure && !dst.exists())
            } else {
                result.getOrThrow()
                check(RomDelta.digest(dst,stop) == j.getString("targetSha256"))
                dst.delete()
            }
            check((target.name in requests) == (case !in listOf("patch","cancel")))
            println("PASS "+case+" "+requests)
        }
    } finally { dst.delete() }
}
