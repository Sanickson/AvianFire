package avianfire

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkLossTest {
    @Test
    fun recognisesNetworkFailures() {
        assertTrue(NetworkLoss.isLoss(SocketException("Connection reset")))
        assertTrue(NetworkLoss.isLoss(EOFException()))
        assertTrue(NetworkLoss.isLoss(IOException("Broken pipe")))
        assertTrue(NetworkLoss.isLoss(SQLException("Error reading data from the connection.", "08006", 335544726)))
        assertTrue(NetworkLoss.isLoss(SQLException("x", "08006")))
        assertTrue(NetworkLoss.isLoss(SQLException("wrapper", "HY000", 0, SocketException("Connection timed out"))))
        assertTrue(NetworkLoss.isLoss(RuntimeException("outer", SQLException("Error writing data to the connection.", "08006"))))
        assertTrue(NetworkLoss.isLoss(SQLException("unavailable", "HY000", 335544741)))
        assertTrue(NetworkLoss.isLoss(SQLException("Unsupported get conversion", "HY000", 0, SQLException("Blob read problem", "HY000", 0, SQLException("Connection closed or no connection available")))))
    }

    @Test
    fun ordinaryErrorsAreNotLoss() {
        assertFalse(NetworkLoss.isLoss(null))
        assertFalse(NetworkLoss.isLoss(SQLException("Dynamic SQL Error", "42000", 335544569)))
        assertFalse(NetworkLoss.isLoss(SQLException("deadlock", "40001", 335544336)))
        assertFalse(NetworkLoss.isLoss(SQLException("Your user name and password are not defined", "08004", 335544472)))
        assertFalse(NetworkLoss.isLoss(IllegalStateException("boom")))
    }
}
