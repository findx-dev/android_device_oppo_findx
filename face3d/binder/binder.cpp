/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

#define LOG_TAG "face3d-binder"

#include <android-base/logging.h>
#include <binder/IServiceManager.h>
#include <binder/Parcel.h>
#include <binder/ProcessState.h>

#include <condition_variable>
#include <mutex>

using android::IBinder;
using android::IServiceManager;
using android::OK;
using android::Parcel;
using android::ProcessState;
using android::sp;
using android::String16;
using android::wp;

namespace {

// Published by the FindXFace3D app, which cannot be a HAL server domain itself.
// It hands out the IFace binder on TRANSACTION_GET_FACE.
const String16 kAppService("org.lineageos.findx.face3d.IFace");
constexpr uint32_t kTransactionGetFace = IBinder::FIRST_CALL_TRANSACTION;
const String16 kHalInstance("android.hardware.biometrics.face.IFace/default");

class DeathWaiter : public IBinder::DeathRecipient {
  public:
    void binderDied(const wp<IBinder>& /* who */) override {
        std::lock_guard<std::mutex> lock(mLock);
        mDied = true;
        mCv.notify_all();
    }

    void wait() {
        std::unique_lock<std::mutex> lock(mLock);
        mCv.wait(lock, [this] { return mDied; });
    }

  private:
    std::mutex mLock;
    std::condition_variable mCv;
    bool mDied = false;
};

}  // namespace

int main() {
    ProcessState::self()->startThreadPool();
    sp<IServiceManager> sm = android::defaultServiceManager();

    for (;;) {
        sp<IBinder> provider = sm->waitForService(kAppService);
        if (provider == nullptr) {
            LOG(ERROR) << "Timed out waiting for the face unlock app";
            continue;
        }

        auto waiter = sp<DeathWaiter>::make();
        if (provider->linkToDeath(waiter) != OK) {
            // Died between lookup and linking, wait for the next instance.
            continue;
        }

        Parcel data, reply;
        sp<IBinder> face;
        if (provider->transact(kTransactionGetFace, data, &reply) != OK ||
            (face = reply.readStrongBinder()) == nullptr) {
            LOG(ERROR) << "Failed to get the face HAL from the app";
            waiter->wait();
            continue;
        }

        android::status_t status = sm->addService(kHalInstance, face);
        if (status != OK) {
            LOG(ERROR) << "Failed to register the face HAL: " << status;
        } else {
            LOG(INFO) << "Registered the face HAL";
        }

        // servicemanager drops the instance once the app dies.
        waiter->wait();
        LOG(WARNING) << "Face unlock app died, waiting for it to come back";
    }
}
