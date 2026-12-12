package wtf.mahdi.glassesconnect.ui.companion;

import org.junit.Test;
import static org.junit.Assert.*;

public class WindowMotionTest {
    @Test public void framesStayWithinArticulatedBoundsWithoutAClockResetJump() {
        WindowMotion m = new WindowMotion();
        for (boolean night : new boolean[]{true, false}) {
            float last = 0;
            int blinks = 0;
            boolean closed = false;
            for (int i=0;i<3600;i++) {
                m.sample(i/60.0,night,false,true,100,false);
                assertTrue(m.blink>=0 && m.blink<=1 && m.wink>=0 && m.wink<=1);
                assertTrue(Math.abs(m.tail)<8 && Math.abs(m.nod)<6);
                assertTrue(Math.abs(m.wave-last)<3);
                if (m.blink>.95 && !closed) blinks++;
                closed = m.blink>.95;
                last=m.wave;
                if (!night) assertEquals(0,m.squeeze,0);
            }
            assertTrue(blinks>=12);
        }
    }

    @Test public void touchTriggersWinkOrHugAndSettlesBackIntoIdle() {
        WindowMotion day=new WindowMotion(), night=new WindowMotion();
        day.sample(6.9,false,false,false,.35,false);
        night.sample(6.9,true,false,false,.35,false);
        assertEquals(1,day.wink,0);
        assertEquals(0,day.blink,0);
        assertTrue(night.squeeze>6);
        assertEquals(1,night.blink,0);
        assertTrue(night.love>0);
        night.sample(9,true,false,false,2.45,false);
        assertEquals(0,night.love,0);
        assertTrue(night.squeeze<3);
    }

    @Test public void underpaintingDoesNotChangeVisibleSceneryOrLeaveChromaPixels() {
        int[] rgb=new int[887*887];
        java.util.Arrays.fill(rgb,0xff998877);
        for(int y=50;y<200;y++) java.util.Arrays.fill(rgb,887*y+400,887*y+540,WindowPuppet.MATTE);
        WindowPuppet.padJoints(rgb);
        for (int value : rgb) assertEquals(0xff998877,value);
    }
}
