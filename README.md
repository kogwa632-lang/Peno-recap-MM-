# peno recap (MM) — Signed Release APK & AAB Project

- **App Name**: `peno recap (MM)`
- **Package Name**: `com.peno.recapmm`
- **Live URL**: `https://movie-recap-api-zqk9.onrender.com`

## အပြည့်အစုံ ပါဝင်ပြီးသားတွေ
- **NO** `Made At WebIntoApp.com` Loading Screen (အမည်းရောင် `#070b14` တန်းပွင့်မယ်)
- **NO** Top Title Bar / ActionBar (`NoActionBar`)
- **NO** Pull-to-Refresh (`SwipeRefreshLayout` လုံးဝ မပါပါ)
- **Smart Back Key**, **Video/Audio File Upload**, **Mic Voice Record**, **Download Manager**
- **Auto Keystore Signing**: Free App Stores (**APKPure, Aptoide, Amazon Appstore, Samsung Galaxy Store, Huawei AppGallery**) အတွက် **Signed `app-release.apk`** တိုက်ရိုက်ထုတ်ပေးပါမယ်။

## APK ထုတ်နည်း (3 ချက်ပဲ)
1. GitHub မှာ Repository အသစ်တစ်ခု ဖန်တီးပြီး ဒီ zip ထဲက ဖိုင်အားလုံးကို Upload တင်ပါ။
2. **Actions** tab → **Build Signed peno recap (MM) APK & AAB** ပြီးတဲ့အထိ 2-3 မိနစ် စောင့်ပါ။
3. အောက်က **Artifacts** ထဲကနေ:
   - `peno-recap-mm-release-apk` → ဖုန်းသွင်းစမ်းရန် + Free App Store တွေပေါ် တင်ရန်
   - `peno-recap-mm-release-aab` → နောက်ပိုင်း Google Play Store တင်ရန်
   - `peno-release-keystore-backup` → နောက် update ထုတ်တဲ့အခါ သုံးဖို့ **လုံခြုံအောင် သိမ်းထားပါ**။
