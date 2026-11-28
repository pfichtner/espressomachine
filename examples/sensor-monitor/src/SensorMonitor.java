import com.github.pfichtner.espressomachine.api.GPIO;
import com.github.pfichtner.espressomachine.api.Serial;
import com.github.pfichtner.espressomachine.api.Delay;

/**
 * Sensor Monitor Example
 * 
 * Combines multiple EspressoMachine APIs to demonstrate:
 * - GPIO.analogRead: Reading sensor values from ADC channels
 * - GPIO.analogWrite: PWM output control for LEDs
 * - Serial: Logging sensor data to console
 * - Delay: Timing control for sampling intervals
 */
public class SensorMonitor {

    // Primitives sourced from a method call, a field load and a conditional
    // are spliced into printf below; each must survive the boxing-null
    // suppression that collectBoxedNulls performs for varargs elements.
    private static int lastSample;
    private static int scaled(int value) { return value + value; }

    public static void main(String[] args) {
        // Initialize serial communication for logging
        Serial.begin(9600);

        // Set up pin 13 as PWM output (built-in LED)
        GPIO.pinMode(13, GPIO.OUTPUT);

        Serial.println("=== Sensor Monitor Started ===");

        // Main measurement loop
        while (true) {
            // Read analog sensor value from channel A0
            int sensorValue = GPIO.analogRead(0);

            // Convert to voltage (0-5V range mapped from 0-1023 ADC)
            float voltage = ((float) sensorValue) * 5.0f / 1023.0f;

            // Control PWM output based on sensor reading
            // Map 0-5V to 0-255 PWM duty cycle
            int pwmValue = (int) (voltage * 255.0f / 5.0f);

            // Write PWM value to pin 13
            GPIO.analogWrite(13, pwmValue);

            // Log to serial monitor - printf expands at compile time, no heap
            Serial.printf("Sensor:%d,V:%d,PWM:%d\r\n",
                    sensorValue, (int) voltage, pwmValue);

            // Primitives from a method call, a field load and a conditional
            // also flow through printf's varargs splice.
            int level = (sensorValue % 3 == 0) ? 0 : ((sensorValue % 3 == 1) ? 128 : 255);
            Serial.printf("c=%d,f=%d,a=%d\r\n",
                    scaled(sensorValue), lastSample, level);

            // Delay between samples (1 second)
            Delay.delay(1000);
        }
    }
}