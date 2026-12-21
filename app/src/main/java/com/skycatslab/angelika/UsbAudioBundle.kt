package com.skycatslab.angelika

/** Optional private build. The app cannot write the executable directory.
 * The old boot path remains available for a phone without the audio bundle. */
internal object UsbAudioBundle {
    private const val DIR = "/data/adb/linda-handy/0a4e6a5443b5"
    private val files = mapOf(
        "linda-guardian" to "4c9512d1cd2f1835d6cb04878106da7590f14e6bc9327291944b4a5862cd50e1",
        "linda-profile" to "635039e0f842d14a908329c662ec0f63dec659cc92137cd182aa7ff7be5cebbe",
        "linda-ids" to "c6414543b2ccdea3f0734e0a611050521da35baba5b7a676b96ed11b36494953",
        "linda-uvc" to "0a4e6a5443b5bf68f8ba3ca6ec6c6c658d65c6d6e4527694af4091adefc2d633"
    )

    fun command(guest: Boolean): String = buildString {
        append("PATH=/system/bin; export PATH; ")
        if (!guest) append("if [ ! -d $DIR ]; then exec /sbin/linda-guardian; fi; ")
        for (dir in listOf("/data/adb", "/data/adb/linda-handy", DIR))
            append("[ ! -L $dir ] && [ \"\$(stat -c %u:%a $dir)\" = 0:700 ] || exit 7; ")
        append("cd $DIR || exit 7; ")
        for ((file, hash) in files) {
            val rights = if (file == "linda-ids" || file == "linda-profile") "400" else "500"
            append("[ ! -L $file ] && [ -f $file ] && [ \"\$(stat -c %u:%a $file)\" = 0:$rights ] && ")
            append("[ \"\$(sha256sum $file | cut -d ' ' -f1)\" = $hash ] || exit 7; ")
        }
        append("exec $DIR/linda-guardian")
        if (guest) append(" local-call")
    }
}
