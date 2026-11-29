# Running the tablet's tests from a computer

The tablet shows only the test. The computer gets the console in its ordinary web browser: pick the test, change
its settings, enter the patient's answers (Ishihara numbers, Worth 4 dot, stereo, red desaturation, Schober), watch
a live picture of the tablet, and save the results. **Nothing is installed on the computer.**

## Each session
1. On the tablet, in the Eye Lab app: **Setup > Link to a computer: On**. The tablet shows an address and a code.
2. Connect the two, any one of these:
   * **USB cable:** plug the tablet into the computer, then on the tablet turn on **USB tethering**
     (Settings > Network > Hotspot & tethering). Works on Windows without drivers; on a Mac only with newer Android.
   * the **same Wi-Fi** network, or the computer joined to the **tablet's hotspot**.
3. On the computer, type the address shown on the tablet (for example `http://192.168.42.129:8765`) into the browser
   and enter the code. Tap the tablet once to begin.

The first time only: in the console, open **Tablet screen** to check the tablet's screen size, and calibrate the
glasses once for the red/green tests. Results show in the console as tests finish; **Save CSV** keeps them (use
participant codes, not names). The tablet's own log keeps them too.

If a work computer blocks USB network devices, use Wi-Fi or the tablet's hotspot instead.

## Optional: the computer-side link (`eyelab_link.py`)
For a computer where you can install things: it runs the link over Android's `adb` and also saves each result to a
CSV on the computer. Needs Python 3 and Google's platform-tools next to the script; start it with the
"Start Eye Lab link" file for Mac or Windows.
