package avianfire

/** Процесс для `SingleInstanceTest`: `first` держит блокировку и сообщает о запросе показать окно, `second` пробует занять её. */
fun main(args: Array<String>) {
    if (args[0] == "first") {
        check(SingleInstance.acquire())
        SingleInstance.onShowRequest { println("show"); System.out.flush() }
        println("ready"); System.out.flush()
        Thread.sleep(30_000)
    } else {
        println(if (SingleInstance.acquire()) "accepted" else "refused"); System.out.flush()
    }
}
