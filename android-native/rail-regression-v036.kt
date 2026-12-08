import app.concat.editor.ui.components.*
import kotlin.math.abs
fun near(a:Float,b:Float)=check(abs(a-b)<0.0001f){"$a != $b"}
fun main() {
    val motion=timeRail(false)
    near(motion.value(0f),.01f);near(motion.value(.4f),.2f);near(motion.value(.6f),.5f)
    near(motion.value(.75f),1f);near(motion.value(.9f),2f);near(motion.value(1f),5f)
    for(i in 1..20)near(motion.value(motion.position(i*.01f)),i*.01f)
    near(timeRail(true).value(0f),.05f)
    val a=waveRail("amplitude")!!;near(a.value(a.position(.4f)),.4f);near(a.value(1f),3f)
    val w=waveRail("wavelength")!!;near(w.value(w.position(10f)),10f);near(w.value(1f),50f)
    val p=waveRail("period")!!;near(p.value(p.position(.35f)),.35f);near(p.value(1f),5f)
    for(r in listOf(motion,a,w,p)) {
        var prev=r.value(0f)
        for(i in 1..1000){val next=r.value(i/1000f);check(next+1e-5f>=prev);prev=next}
    }
    println("Nonlinear slider regression passed")
}
