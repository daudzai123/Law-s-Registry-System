package com.mcit.service;

import com.mcit.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class RestoreProgressServiceTest {
    @Test void stagesUseMeasuredPercentAndDatabaseStageIsIndeterminate() throws Exception {
        var progress=new RestoreProgressService();
        try {
            String id=progress.create("admin");
            assertEquals("WAITING",progress.get(id,"admin").stage());
            String result=progress.track(id,"admin",()->{
                progress.update("EXTRACTING",25,25,100);
                assertEquals(25,progress.get(id,"admin").percent());
                assertFalse(progress.get(id,"admin").finished());
                progress.update("RESTORING_DATABASE",null,0,0);
                assertNull(progress.get(id,"admin").percent());
                return "Restore completed with warnings";
            });
            var completed=progress.get(id,"admin");
            assertTrue(completed.finished());assertFalse(completed.failed());assertEquals(100,completed.percent());
            assertEquals(result,completed.message());
            progress.update("VERIFYING_FILES",0,0,1);
            assertEquals("COMPLETED",progress.get(id,"admin").stage());
        } finally {progress.close();}
    }
    @Test void failureIsReportedAndSessionCannotRestoreTwice() throws Exception {
        var progress=new RestoreProgressService();
        try {
            String id=progress.create("admin");
            assertThrows(IOException.class,()->progress.track(id,"admin",()->{throw new IOException("failed");}));
            assertTrue(progress.get(id,"admin").failed());
            assertTrue(progress.get(id,"admin").finished());
            assertEquals("Backup or restore failed.",progress.get(id,"admin").message());
            assertThrows(IllegalStateException.class,()->progress.track(id,"admin",()->"again"));
        } finally {progress.close();}
    }
    @Test void anotherUserCannotReadOrClaimRestoreProgress() {
        var progress=new RestoreProgressService();
        try {
            String id=progress.create("admin");
            assertThrows(ResourceNotFoundException.class,()->progress.get(id,"someone-else"));
            assertThrows(ResourceNotFoundException.class,()->progress.track(id,"someone-else",()->"restore"));
        } finally {progress.close();}
    }
}
