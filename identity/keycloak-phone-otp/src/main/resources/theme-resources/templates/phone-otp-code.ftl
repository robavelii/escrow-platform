<#-- Customer sign-in, step 2: the code sent by SMS (et.escrow.keycloak.phoneotp.PhoneOtpAuthenticator). -->
<#import "template.ftl" as layout>
<@layout.registrationLayout displayMessage=true; section>
    <#if section = "header">
        ${msg("phoneOtpTitle")}
    <#elseif section = "form">
        <form id="kc-phone-otp-code" class="${properties.kcFormClass!}" action="${url.loginAction}" method="post">
            <div class="${properties.kcFormGroupClass!}">
                <label for="code" class="${properties.kcLabelClass!}">${msg("phoneOtpCodeLabel", phone)}</label>
                <input id="code" name="code" type="text" inputmode="numeric" autocomplete="one-time-code"
                       pattern="[0-9 ]*" maxlength="${codeLength + 4}" class="${properties.kcInputClass!}" autofocus/>
            </div>
            <div id="kc-form-buttons" class="${properties.kcFormButtonsClass!}">
                <input class="${properties.kcButtonClass!} ${properties.kcButtonPrimaryClass!} ${properties.kcButtonBlockClass!} ${properties.kcButtonLargeClass!}"
                       name="verify" id="kc-verify" type="submit" value="${msg("phoneOtpVerify")}"/>
            </div>
            <div class="${properties.kcFormGroupClass!}">
                <button class="${properties.kcButtonClass!} ${properties.kcButtonDefaultClass!}" name="resend" type="submit" formnovalidate>${msg("phoneOtpResend")}</button>
                <button class="${properties.kcButtonClass!} ${properties.kcButtonDefaultClass!}" name="restart" type="submit" formnovalidate>${msg("phoneOtpChangeNumber")}</button>
            </div>
        </form>
    </#if>
</@layout.registrationLayout>
