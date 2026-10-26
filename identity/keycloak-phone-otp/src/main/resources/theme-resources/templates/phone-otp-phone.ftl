<#-- Customer sign-in, step 1: the phone number (et.escrow.keycloak.phoneotp.PhoneOtpAuthenticator). -->
<#import "template.ftl" as layout>
<@layout.registrationLayout displayMessage=true; section>
    <#if section = "header">
        ${msg("phoneOtpTitle")}
    <#elseif section = "form">
        <form id="kc-phone-otp-phone" class="${properties.kcFormClass!}" action="${url.loginAction}" method="post">
            <div class="${properties.kcFormGroupClass!}">
                <label for="phone" class="${properties.kcLabelClass!}">${msg("phoneOtpPhoneLabel")}</label>
                <input id="phone" name="phone" type="tel" inputmode="tel" autocomplete="tel" value="${phone!''}"
                       placeholder="09XX XXX XXX" class="${properties.kcInputClass!}" autofocus required/>
            </div>
            <div id="kc-form-buttons" class="${properties.kcFormButtonsClass!}">
                <input class="${properties.kcButtonClass!} ${properties.kcButtonPrimaryClass!} ${properties.kcButtonBlockClass!} ${properties.kcButtonLargeClass!}"
                       name="send" id="kc-send" type="submit" value="${msg("phoneOtpSendCode")}"/>
            </div>
        </form>
    </#if>
</@layout.registrationLayout>
