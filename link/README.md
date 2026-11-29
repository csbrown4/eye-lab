# Eye Lab link: run the tablet's tests from a computer

The tablet shows only the test. The computer gets the console: pick the test, change its settings, enter the
patient's answers (Ishihara numbers, Worth 4 dot, stereo, red desaturation, Schober), watch a live picture of the
tablet, and collect the results. The link runs over the USB cable; nothing goes over the internet.

## Once, on the tablet
1. Settings > About tablet: tap **Build number** 7 times (this turns on Developer options).
2. Settings > Developer options: turn on **USB debugging**.

## Once, on the computer
1. **Python 3.** Mac: if Terminal says python3 needs the developer tools, accept the install. Windows: install it
   from python.org (tick "Add to PATH").
2. **adb** (Android's USB tool): download Google's *SDK Platform-Tools* for your system and put the
   `platform-tools` folder inside this folder (next to `eyelab_link.py`). On a Mac with Homebrew,
   `brew install android-platform-tools` works too.

## Each session
1. Plug the tablet in with a USB data cable.
2. Double-click **Start Eye Lab link (Mac).command** or **Start Eye Lab link (Windows).bat**. (Mac, first time:
   right-click > Open, because the file isn't from the App Store.) Keep the window that opens.
3. The first time, the tablet asks **Allow USB debugging?**: tick *Always allow* and tap Allow.
4. The console opens in the computer's browser and the tests open on the tablet by themselves (or press
   **Open on tablet**). Tap the tablet once to begin.
5. The first time only: in the console, open **Tablet screen** and set the tablet's screen size (or do the bank-card
   check), and calibrate the glasses once for the red/green tests. The linked tests keep their own settings,
   separate from the normal app.

Results are saved as they come in, in the `sessions` folder (one CSV per day, opens in Excel), and the console can
save a CSV too. Use participant codes, not names.

## If it doesn't connect
* The console says *adb not found*: the `platform-tools` folder isn't next to the script.
* *not allowed yet*: unlock the tablet and accept the USB debugging prompt (try another cable or port if it never
  appears; some cables only charge).
* The tablet shows *waiting for the computer*: the link window on the computer was closed, or the cable came out.
* No adb at all: turn on USB tethering on the tablet, start the link with `python3 eyelab_link.py --lan`, and on the
  tablet open `http://<the computer's address shown in the window>:8765/`. (Without adb the camera tests won't run
  in the tablet's browser.)
